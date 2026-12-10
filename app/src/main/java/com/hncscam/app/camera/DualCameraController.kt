package com.hncscam.app.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.hypot
import kotlin.math.roundToInt

data class CameraLensInfo(
    val cameraId: String,
    val supportsRaw: Boolean,
    val eq35mm: Int,
    val sensorOrientation: Int
)

data class RawCaptureBundle(
    val rawImage: Image,
    val captureResult: TotalCaptureResult,
    val characteristics: CameraCharacteristics
)

class DualCameraController(
    private val cameraManager: CameraManager,
    private val backgroundHandler: Handler,
    private val onCameraOpened: (CameraLensInfo, Size, Boolean) -> Unit,
    private val onRawReady: (RawCaptureBundle) -> Unit,
    private val onJpegFallbackReady: (ByteArray, Int) -> Unit,
    private val onError: (String) -> Unit
) {
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var captureImageReader: ImageReader? = null
    private var activeChars: CameraCharacteristics? = null
    private var activeLens: CameraLensInfo? = null
    private var usingRawMode = false
    private var openToken = 0

    private val pendingImages = ConcurrentHashMap<Long, Image>()
    private val pendingResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    @Volatile private var evCompValue = -0.3f

    fun listRearLenses(): List<CameraLensInfo> = cameraManager.cameraIdList.mapNotNull { id ->
        val chars = cameraManager.getCameraCharacteristics(id)
        if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) return@mapNotNull null
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@mapNotNull null
        if (map.getOutputSizes(SurfaceTexture::class.java).isNullOrEmpty()) return@mapNotNull null

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val supportsRaw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
            !map.getOutputSizes(ImageFormat.RAW_SENSOR).isNullOrEmpty()
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.5f
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val diag = if (sensorSize != null && sensorSize.width > 0f && sensorSize.height > 0f) {
            hypot(sensorSize.width.toDouble(), sensorSize.height.toDouble()).toFloat()
        } else 7.2f
        val eq35 = (focal * (43.27f / diag)).roundToInt().coerceIn(10, 400)
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        CameraLensInfo(id, supportsRaw, eq35, orientation)
    }.sortedByDescending { it.supportsRaw }

    fun openLens(lens: CameraLensInfo, surfaceTexture: SurfaceTexture) {
        backgroundHandler.post { openLensInternal(lens, surfaceTexture, allowRaw = lens.supportsRaw) }
    }

    @SuppressLint("MissingPermission")
    private fun openLensInternal(lens: CameraLensInfo, surfaceTexture: SurfaceTexture, allowRaw: Boolean) {
        closeInternal()
        val token = ++openToken
        activeLens = lens
        val chars = cameraManager.getCameraCharacteristics(lens.cameraId).also { activeChars = it }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return onError("无法读取相机流配置")

        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        val previewSize = previewSizes.filter { it.width <= 1920 && it.height <= 1440 }
            .maxByOrNull { it.width * it.height }
            ?: previewSizes.minByOrNull { it.width * it.height }
            ?: Size(1440, 1080)

        surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surf = Surface(surfaceTexture).also { previewSurface = it }

        usingRawMode = false
        if (allowRaw) {
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR) ?: emptyArray()
            val bestRaw = rawSizes.filter { it.width <= 4608 && it.height <= 3500 }
                .maxByOrNull { it.width * it.height }
                ?: rawSizes.minByOrNull { it.width * it.height }
            if (bestRaw != null) {
                usingRawMode = true
                captureImageReader = ImageReader.newInstance(bestRaw.width, bestRaw.height, ImageFormat.RAW_SENSOR, 2).apply {
                    setOnImageAvailableListener({ r ->
                        val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                        pendingImages[img.timestamp] = img
                        tryDispatchRaw(img.timestamp)
                    }, backgroundHandler)
                }
            }
        }

        if (!usingRawMode) {
            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()
            val bestJpeg = jpegSizes.filter { it.width <= 4200 }
                .maxByOrNull { it.width * it.height }
                ?: jpegSizes.minByOrNull { it.width * it.height }
                ?: Size(1920, 1440)
            captureImageReader = ImageReader.newInstance(bestJpeg.width, bestJpeg.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ r ->
                    val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    img.close()
                    onJpegFallbackReady(bytes, lens.sensorOrientation)
                }, backgroundHandler)
            }
        }

        try {
            cameraManager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (token != openToken) { device.close(); return }
                    cameraDevice = device
                    createSession(surf, lens, previewSize, surfaceTexture, token)
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close(); if (cameraDevice == device) cameraDevice = null
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close(); if (cameraDevice == device) cameraDevice = null
                    onError("相机打开失败 (错误码 $error)")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            onError("打开相机异常: ${e.message}")
        }
    }

    private fun createSession(
        surf: Surface,
        lens: CameraLensInfo,
        previewSize: Size,
        surfaceTexture: SurfaceTexture,
        token: Int
    ) {
        val device = cameraDevice ?: return
        val captureSurf = captureImageReader?.surface ?: return
        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(surf, captureSurf),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (token != openToken || cameraDevice == null) {
                            try { session.close() } catch (_: Exception) {}
                            return
                        }
                        captureSession = session
                        applyPreviewRequest()
                        onCameraOpened(lens, previewSize, usingRawMode)
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        // Graceful fallback: if RAW stream combo rejected by HAL, retry in standard JPEG mode
                        if (usingRawMode && token == openToken) {
                            openLensInternal(lens, surfaceTexture, allowRaw = false)
                        } else {
                            onError("相机管线配置失败，请尝试切换镜头")
                        }
                    }
                },
                backgroundHandler
            )
        } catch (e: Exception) {
            onError("创建会话失败: ${e.message}")
        }
    }

    fun updateExposureEv(ev: Float) {
        evCompValue = ev
        backgroundHandler.post { applyPreviewRequest() }
    }

    /** Tap-to-focus & touch metering on normalized screen coordinates [0..1] */
    fun focusAt(normX: Float, normY: Float) {
        backgroundHandler.post {
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val surf = previewSurface ?: return@post
            val chars = activeChars ?: return@post
            val sensorRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxAf <= 0 && maxAe <= 0) return@post

            val flip270 = (activeLens?.sensorOrientation == 270)
            val ux = if (flip270) 1f - normY else normY
            val uy = if (flip270) normX else 1f - normX
            val sx = (ux * sensorRect.width()).roundToInt().coerceIn(0, sensorRect.width() - 1)
            val sy = (uy * sensorRect.height()).roundToInt().coerceIn(0, sensorRect.height() - 1)
            val half = (minOf(sensorRect.width(), sensorRect.height()) * 0.08f).roundToInt()
            val rect = MeteringRectangle(
                (sx - half).coerceAtLeast(0),
                (sy - half).coerceAtLeast(0),
                (half * 2).coerceAtMost(sensorRect.width()),
                (half * 2).coerceAtMost(sensorRect.height()),
                MeteringRectangle.METERING_WEIGHT_MAX - 1
            )

            try {
                val trigger = buildBasePreviewRequest(device, surf, chars).apply {
                    if (maxAf > 0) {
                        set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    if (maxAe > 0) {
                        set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                    }
                }
                session.capture(trigger.build(), null, backgroundHandler)

                val repeating = buildBasePreviewRequest(device, surf, chars).apply {
                    if (maxAf > 0) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    if (maxAe > 0) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                }
                session.setRepeatingRequest(repeating.build(), null, backgroundHandler)
            } catch (_: Exception) {
            }
        }
    }

    private fun computeEvSteps(chars: CameraCharacteristics): Int {
        val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.333f
        val range: Range<Int> = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-6, 6)
        return (if (step > 1e-4f) (evCompValue / step).roundToInt() else 0).coerceIn(range.lower, range.upper)
    }

    private fun buildBasePreviewRequest(
        device: CameraDevice,
        surf: Surface,
        chars: CameraCharacteristics
    ): CaptureRequest.Builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(surf)
        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, computeEvSteps(chars))

        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        if (edgeModes.contains(CaptureRequest.EDGE_MODE_OFF)) set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        if (nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)) {
            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
        }
    }

    private fun applyPreviewRequest() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surf = previewSurface ?: return
        val chars = activeChars ?: return
        try {
            session.setRepeatingRequest(buildBasePreviewRequest(device, surf, chars).build(), null, backgroundHandler)
        } catch (_: Exception) {
        }
    }

    fun capturePhoto() {
        backgroundHandler.post {
            val device = cameraDevice
            val session = captureSession
            val readerSurf = captureImageReader?.surface
            val chars = activeChars
            if (device == null || session == null || readerSurf == null || chars == null) {
                onError("相机尚未就绪，请稍后再试")
                return@post
            }

            try {
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(readerSurf)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, computeEvSteps(chars))
                    if (usingRawMode) {
                        set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    } else {
                        set(CaptureRequest.JPEG_QUALITY, 96.toByte())
                        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
                        if (edgeModes.contains(CaptureRequest.EDGE_MODE_OFF)) set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    }
                }
                session.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                        if (usingRawMode) {
                            val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                            pendingResults[ts] = res
                            tryDispatchRaw(ts)
                        }
                    }
                    override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                        onError("拍摄失败，请重试")
                    }
                }, backgroundHandler)
            } catch (e: Exception) {
                onError("触发快门失败: ${e.message}")
            }
        }
    }

    private fun tryDispatchRaw(ts: Long) {
        val img = pendingImages[ts]
        val res = pendingResults[ts]
        val chars = activeChars
        if (img != null && res != null && chars != null) {
            pendingImages.remove(ts)
            pendingResults.remove(ts)
            onRawReady(RawCaptureBundle(img, res, chars))
        }
    }

    fun close() {
        backgroundHandler.post { closeInternal() }
    }

    private fun closeInternal() {
        openToken++
        try { captureSession?.close() } catch (_: Exception) {}
        try { cameraDevice?.close() } catch (_: Exception) {}
        try { captureImageReader?.close() } catch (_: Exception) {}
        try { previewSurface?.release() } catch (_: Exception) {}
        captureSession = null; cameraDevice = null; captureImageReader = null; previewSurface = null
        pendingImages.values.forEach { try { it.close() } catch (_: Exception) {} }
        pendingImages.clear()
        pendingResults.clear()
    }
}
