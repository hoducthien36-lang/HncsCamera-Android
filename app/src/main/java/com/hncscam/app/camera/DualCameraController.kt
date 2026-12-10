package com.hncscam.app.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

data class CameraLensInfo(
    val cameraId: String,
    val supportsRaw: Boolean,
    val focalLengthMm: Float,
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
    private val onCameraOpened: (CameraLensInfo, Size) -> Unit,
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

    private val pendingImages = ConcurrentHashMap<Long, Image>()
    private val pendingResults = ConcurrentHashMap<Long, TotalCaptureResult>()

    private var evCompValue = -0.3f

    fun listRearLenses(): List<CameraLensInfo> {
        val list = mutableListOf<CameraLensInfo>()
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            val supportsRaw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val focal = focals?.firstOrNull() ?: 4.5f
            val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            list.add(CameraLensInfo(id, supportsRaw, focal, orientation))
        }
        // Prefer RAW-capable lenses first
        return list.sortedByDescending { it.supportsRaw }
    }

    @SuppressLint("MissingPermission")
    fun openLens(lens: CameraLensInfo, surfaceTexture: SurfaceTexture) {
        close()
        activeLens = lens
        val chars = cameraManager.getCameraCharacteristics(lens.cameraId)
        activeChars = chars

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map == null) {
            onError("无法读取相机流配置")
            return
        }

        // Choose a clean 1080p-class 4:3 or 16:9 preview size
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        val chosenPreview = previewSizes
            .filter { it.width <= 1920 && it.height <= 1440 }
            .maxByOrNull { it.width * it.height }
            ?: previewSizes.minByOrNull { it.width * it.height }
            ?: Size(1440, 1080)

        surfaceTexture.setDefaultBufferSize(chosenPreview.width, chosenPreview.height)
        val surf = Surface(surfaceTexture)
        previewSurface = surf

        // Configure Route B capture reader (RAW_SENSOR preferred, JPEG fallback)
        if (lens.supportsRaw) {
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            val bestRaw = rawSizes?.maxByOrNull { it.width * it.height }
            if (bestRaw != null) {
                captureImageReader = ImageReader.newInstance(
                    bestRaw.width, bestRaw.height, ImageFormat.RAW_SENSOR, 2
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        pendingImages[img.timestamp] = img
                        tryDispatchRaw(img.timestamp)
                    }, backgroundHandler)
                }
            }
        }

        if (captureImageReader == null) {
            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)
            val bestJpeg = jpegSizes
                ?.filter { it.width <= 4200 }
                ?.maxByOrNull { it.width * it.height }
                ?: jpegSizes?.maxByOrNull { it.width * it.height }
                ?: Size(1920, 1440)

            captureImageReader = ImageReader.newInstance(
                bestJpeg.width, bestJpeg.height, ImageFormat.JPEG, 2
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    img.close()
                    onJpegFallbackReady(bytes, lens.sensorOrientation)
                }, backgroundHandler)
            }
        }

        try {
            cameraManager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createDualSession(surf, lens, chosenPreview)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    onError("相机打开失败 (错误码 $error)")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            onError("打开相机异常: ${e.message}")
        }
    }

    private fun createDualSession(surf: Surface, lens: CameraLensInfo, previewSize: Size) {
        val device = cameraDevice ?: return
        val captureSurface = captureImageReader?.surface ?: return

        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(surf, captureSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        applyCleanPreviewRequest()
                        onCameraOpened(lens, previewSize)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("相机管线配置失败")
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
        applyCleanPreviewRequest()
    }

    private fun computeEvSteps(chars: CameraCharacteristics, ev: Float): Int {
        val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.333f
        val range: Range<Int> = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-6, 6)
        val rawSteps = if (step > 1e-4f) (ev / step).roundToInt() else 0
        return rawSteps.coerceIn(range.lower, range.upper)
    }

    private fun applyCleanPreviewRequest() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surf = previewSurface ?: return
        val chars = activeChars ?: return

        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surf)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, computeEvSteps(chars, evCompValue))

                // Strip harsh phone digital sharpening & heavy denoise smear where supported
                val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
                if (edgeModes.contains(CaptureRequest.EDGE_MODE_OFF)) {
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                }
                val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
                if (nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)) {
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                }
                val tmModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
                if (tmModes.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) {
                    val gentleCurve = floatArrayOf(
                        0.00f, 0.00f,
                        0.18f, 0.16f,
                        0.50f, 0.50f,
                        0.82f, 0.85f,
                        1.00f, 0.97f
                    )
                    set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                    set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(gentleCurve, gentleCurve, gentleCurve))
                }
            }
            session.setRepeatingRequest(req.build(), null, backgroundHandler)
        } catch (_: Exception) {
        }
    }

    fun capturePhoto() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val readerSurface = captureImageReader?.surface ?: return
        val chars = activeChars ?: return
        val lens = activeLens ?: return

        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, computeEvSteps(chars, evCompValue))
                if (lens.supportsRaw) {
                    set(
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON
                    )
                } else {
                    set(CaptureRequest.JPEG_QUALITY, 96.toByte())
                    val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
                    if (edgeModes.contains(CaptureRequest.EDGE_MODE_OFF)) {
                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    }
                }
            }

            session.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (lens.supportsRaw) {
                        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                        pendingResults[ts] = result
                        tryDispatchRaw(ts)
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    onError("拍摄失败，请重试")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            onError("触发快门失败: ${e.message}")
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
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { captureImageReader?.close() } catch (_: Exception) {}
        captureImageReader = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
        pendingImages.values.forEach { try { it.close() } catch (_: Exception) {} }
        pendingImages.clear()
        pendingResults.clear()
    }
}
