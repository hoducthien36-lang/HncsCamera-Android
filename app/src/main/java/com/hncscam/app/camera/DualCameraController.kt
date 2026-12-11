package com.hncscam.app.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.math.exp
import kotlin.math.roundToInt

class RawFrameSnapshot(
    val bayerBuffer: ByteBuffer,
    val width: Int,
    val height: Int,
    val timestampNs: Long,
    val captureResult: TotalCaptureResult,
    val characteristics: CameraCharacteristics,
    val isFront: Boolean,
    val zoomRatio: Float,
    val isFullMaxRes: Boolean,
    val exposureTimeNs: Long,
    val isoSensitivity: Int,
    val afFocused: Boolean
) {
    companion object {
        fun copyFromImage(
            image: Image,
            result: TotalCaptureResult,
            chars: CameraCharacteristics,
            isFront: Boolean,
            zoomRatio: Float,
            isFullMaxRes: Boolean
        ): RawFrameSnapshot {
            val w = image.width; val h = image.height
            val plane = image.planes[0]
            val src = plane.buffer
            val rowBytes = w * 2
            val dst = ByteBuffer.allocateDirect(rowBytes * h).order(ByteOrder.nativeOrder())
            val totalBytes = rowBytes * h
            if (plane.rowStride == rowBytes && src.capacity() >= totalBytes) {
                src.position(0)
                src.limit(totalBytes)
                dst.put(src)
            } else {
                val row = ByteArray(rowBytes)
                for (y in 0 until h) {
                    src.position(y * plane.rowStride)
                    src.get(row, 0, rowBytes)
                    dst.put(row)
                }
            }
            dst.position(0)
            val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 16_666_667L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 200
            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
            val focused = (afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                afState == CaptureResult.CONTROL_AF_STATE_INACTIVE ||
                afState == null)
            return RawFrameSnapshot(dst, w, h, image.timestamp, result, chars, isFront, zoomRatio, isFullMaxRes, expNs, iso, focused)
        }
    }
}

class DualCameraController(
    private val cameraManager: CameraManager,
    private val backgroundHandler: Handler,
    private val onCameraOpened: (CameraLensInfo, Size, Boolean, Boolean, Boolean, Boolean) -> Unit,
    private val onPreviewIlluminantChanged: (Float) -> Unit,
    private val onHlg10Fallback: () -> Unit,
    private val onRawBurstReady: (List<RawFrameSnapshot>, Boolean, Boolean, Boolean) -> Unit,
    private val onJpegFallbackReady: (ByteArray, CameraLensInfo) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val ZSL_RING_CAPACITY = 4
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var hlgRecordSurface: Surface? = null
    private var captureImageReader: ImageReader? = null
    private var activeChars: CameraCharacteristics? = null
    private var activeLens: CameraLensInfo? = null
    private var activeSurfaceTexture: SurfaceTexture? = null

    private var usingRawMode = false
    private var usingPhysicalBinding = false
    private var activeOpenId: String = "0"
    private var usingMaxRes50Mp = false
    private var zslStreamActive = false
    private var hlg10SessionActive = false
    private var openToken = 0

    private val pendingImages = ConcurrentHashMap<Long, Image>()
    private val pendingResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    private data class ZslEntry(val image: Image, val result: TotalCaptureResult)
    private val zslRing = ArrayDeque<ZslEntry>()

    private val burstCollected = mutableListOf<RawFrameSnapshot>()
    private var expectedBurstCount = 0
    private var activeBurstId = 0
    private var activeBurstIsElectronicNd = false
    private var activeBurstIsMfsr = false
    @Volatile private var videoModeActive = false
    @Volatile private var tapAfLockActive = false
    @Volatile private var lastAfState = CaptureResult.CONTROL_AF_STATE_INACTIVE
    private var waitingAfLock = false
    private var pendingAfCapture: (() -> Unit)? = null
    private val tapAfReleaseRunnable = Runnable { if (tapAfLockActive) { tapAfLockActive = false; sendAfCancelAndResumePreview() } }

    @Volatile private var evCompValue = 0.0f
    @Volatile private var zoomRatio = 1.0f
    @Volatile private var flashMode = FlashMode.OFF
    @Volatile private var stabilizationMode = StabilizationMode.HYBRID
    @Volatile private var hardwarePreviewEisActive = false
    @Volatile private var desiredZslMode = true
    @Volatile private var desiredFullRes50Mp = false
    @Volatile private var hybridAeMode = HybridAeMode.AUTO
    @Volatile private var manualIso = 200
    @Volatile private var manualShutterNs = 16_666_667L
    @Volatile private var manualCctEnabled = false
    @Volatile private var manualKelvin = 5200
    @Volatile private var manualTint = 0
    @Volatile private var manualFocusEnabled = false
    @Volatile private var manualFocusDiopters = 0.0f
    @Volatile private var userTapAfRect: MeteringRectangle? = null
    @Volatile private var userTapAeRect: MeteringRectangle? = null
    @Volatile private var activeMinZoom = 1.0f
    @Volatile private var activeMaxZoom = 10.0f
    @Volatile private var lastAutoExposureNs = 0L
    @Volatile private var lastAutoIso = 0
    private var lastIlluminantReportMs = 0L

    private val handlerExecutor = Executor { cmd -> backgroundHandler.post(cmd) }

    fun detectAllLenses(): List<CameraLensInfo> = CameraLensDetector.detectAllLenses(cameraManager)

    fun openLens(
        lens: CameraLensInfo,
        surfaceTexture: SurfaceTexture,
        enableZsl: Boolean = desiredZslMode,
        enableFullRes: Boolean = desiredFullRes50Mp,
        hlg10VideoSurface: Surface? = null
    ) {
        desiredZslMode = enableZsl
        desiredFullRes50Mp = enableFullRes
        activeSurfaceTexture = surfaceTexture
        zoomRatio = lens.defaultZoom.coerceIn(lens.minZoom, lens.maxZoom)
        manualFocusEnabled = false
        userTapAfRect = null
        userTapAeRect = null
        tapAfLockActive = false
        backgroundHandler.post {
            val allowRaw = hlg10VideoSurface == null && lens.supportsRaw
            val wantMaxRes = hlg10VideoSurface == null && enableFullRes && lens.hasDistinctFullResMode
            openLensInternal(
                lens, surfaceTexture,
                allowRaw = allowRaw,
                allowZsl = allowRaw && enableZsl && !wantMaxRes,
                allowMaxRes = wantMaxRes,
                tryPhysicalBind = (lens.physicalCameraId != null),
                hlg10Surface = hlg10VideoSurface
            )
        }
    }

    fun reconfigureForHlg10Video(hlg10Surface: Surface?) {
        val lens = activeLens ?: return
        val st = activeSurfaceTexture ?: return
        openLens(lens, st, desiredZslMode, desiredFullRes50Mp, hlg10Surface)
    }

    fun setVideoMode(video: Boolean, onUpdated: ((Boolean) -> Unit)? = null) {
        videoModeActive = video
        backgroundHandler.post { applyPreviewRequest(); onUpdated?.invoke(hardwarePreviewEisActive) }
    }

    fun setZslEnabled(enabled: Boolean) {
        if (desiredZslMode == enabled) return
        desiredZslMode = enabled
        val lens = activeLens ?: return
        val st = activeSurfaceTexture ?: return
        if (hlg10SessionActive || usingMaxRes50Mp) return
        openLens(lens, st, enabled, desiredFullRes50Mp, null)
    }

    fun setFullResolution50Mp(enabled: Boolean) {
        if (desiredFullRes50Mp == enabled) return
        desiredFullRes50Mp = enabled
        val lens = activeLens ?: return
        val st = activeSurfaceTexture ?: return
        if (hlg10SessionActive) return
        openLens(lens, st, desiredZslMode, enabled, null)
    }

    @SuppressLint("MissingPermission")
    private fun openLensInternal(
        lens: CameraLensInfo,
        surfaceTexture: SurfaceTexture,
        allowRaw: Boolean,
        allowZsl: Boolean,
        allowMaxRes: Boolean,
        tryPhysicalBind: Boolean,
        hlg10Surface: Surface?,
        overrideOpenId: String? = null
    ) {
        closeInternal()
        val token = ++openToken
        activeLens = lens
        hlgRecordSurface = hlg10Surface
        val targetOpenId = overrideOpenId ?: lens.openCameraId
        activeOpenId = targetOpenId
        usingPhysicalBinding = (overrideOpenId == null && tryPhysicalBind && lens.physicalCameraId != null)

        // Read the exact characteristics matching the active camera (physical sub-sensor OR logical fallback parent!)
        val charId = if (usingPhysicalBinding) lens.characteristicsId else targetOpenId
        val chars = cameraManager.getCameraCharacteristics(charId).also { activeChars = it }
        val (curMinZ, curMaxZ) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                ?.let { it.lower.coerceIn(0.4f, 1.0f) to it.upper.coerceIn(1.0f, 30.0f) }
                ?: (1.0f to (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f).coerceIn(1f, 30f))
        } else {
            1.0f to (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f).coerceIn(1f, 30f)
        }
        activeMinZoom = curMinZ; activeMaxZoom = curMaxZ
        zoomRatio = zoomRatio.coerceIn(curMinZ, curMaxZ)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return onError("无法读取相机流配置")

        // Pick crisp native 4:3 preview size matching full sensor aspect ratio!
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        val previewSize = previewSizes
            .filter { it.width <= 1920 && it.height <= 1440 }
            .sortedWith(compareBy<Size> { kotlin.math.abs(it.width.toFloat() / it.height - 4f / 3f) }.thenByDescending { it.width * it.height })
            .firstOrNull()
            ?: previewSizes.minByOrNull { it.width * it.height }
            ?: Size(1440, 1080)

        surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surf = Surface(surfaceTexture).also { previewSurface = it }

        hlg10SessionActive = (hlg10Surface != null && lens.supportsHlg10 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        val effectiveAllowRaw = !hlg10SessionActive && allowRaw && (usingPhysicalBinding || lens.defaultZoom in 0.95f..1.15f)
        usingRawMode = false
        usingMaxRes50Mp = false
        zslStreamActive = false

        if (effectiveAllowRaw) {
            val chosenRaw = if (allowMaxRes && lens.maxResRawSize != null) {
                usingMaxRes50Mp = true
                lens.maxResRawSize
            } else {
                lens.binnedRawSize
            }
            if (chosenRaw != null) {
                usingRawMode = true
                zslStreamActive = allowZsl && !usingMaxRes50Mp
                // Single-slot/2-slot reader for 50MP (saves ~300MB RAM!), 10-slot for fast 12MP ZSL/burst!
                val slots = if (usingMaxRes50Mp) 2 else 10
                captureImageReader = ImageReader.newInstance(chosenRaw.width, chosenRaw.height, ImageFormat.RAW_SENSOR, slots).apply {
                    setOnImageAvailableListener({ r ->
                        val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                        if (!zslStreamActive && expectedBurstCount <= 0) { runCatching { img.close() }; return@setOnImageAvailableListener }
                        pendingImages[img.timestamp] = img
                        evictStalePendingRaw()
                        tryMatchRaw(img.timestamp)
                    }, backgroundHandler)
                }
            }
        }

        if (!usingRawMode && !hlg10SessionActive) {
            val activeJpegSizes = map.getOutputSizes(ImageFormat.JPEG)
            val fallbackBinnedJpeg = activeJpegSizes
                ?.filter { it.width <= 4608 && it.height <= 3500 }
                ?.maxByOrNull { it.width.toLong() * it.height }
                ?: activeJpegSizes?.maxByOrNull { it.width.toLong() * it.height }
                ?: Size(1920, 1440)
            val chosenJpeg = if (overrideOpenId != null || !usingPhysicalBinding && lens.physicalCameraId != null) {
                fallbackBinnedJpeg
            } else if (allowMaxRes && lens.maxResJpegSize != null) {
                usingMaxRes50Mp = true
                lens.maxResJpegSize
            } else {
                lens.binnedJpegSize ?: fallbackBinnedJpeg
            }
            captureImageReader = ImageReader.newInstance(chosenJpeg.width, chosenJpeg.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ r ->
                    val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    img.close()
                    onJpegFallbackReady(bytes, lens)
                }, backgroundHandler)
            }
        }

        fun tryFallbackToLogicalParent(reason: String) {
            val fbId = lens.fallbackLogicalId
            if (fbId != null && fbId != targetOpenId && !lens.isFront) {
                applyLogicalFallbackZoom(fbId, lens)
                openLensInternal(
                    lens, surfaceTexture,
                    allowRaw = false, allowZsl = false, allowMaxRes = false,
                    tryPhysicalBind = false, hlg10Surface = null, overrideOpenId = fbId
                )
            } else {
                onError(reason)
            }
        }

        try {
            cameraManager.openCamera(targetOpenId, object : CameraDevice.StateCallback() {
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
                    if (token == openToken) tryFallbackToLogicalParent("相机打开失败 (错误码 $error)")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            tryFallbackToLogicalParent("打开相机异常: ${e.message}")
        }
    }

    private fun applyLogicalFallbackZoom(parentId: String, lens: CameraLensInfo) {
        val parentRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { cameraManager.getCameraCharacteristics(parentId).get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) }.getOrNull()
        } else null
        val lo = parentRange?.lower ?: 0.5f
        val hi = parentRange?.upper ?: 10.0f
        val desired = when (lens.role) {
            LensRole.TELEPHOTO -> (lens.eq35mm / 24f).coerceIn(2.0f, hi)
            LensRole.ULTRA_WIDE, LensRole.MACRO -> lo.coerceIn(0.5f, 0.8f)
            else -> lens.defaultZoom
        }
        zoomRatio = desired.coerceIn(lo, hi)
    }

    private fun createSession(
        surf: Surface,
        lens: CameraLensInfo,
        previewSize: Size,
        surfaceTexture: SurfaceTexture,
        token: Int
    ) {
        val device = cameraDevice ?: return
        val stateCb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (token != openToken || cameraDevice == null) { runCatching { session.close() }; return }
                captureSession = session
                applyPreviewRequest()
                onCameraOpened(lens, previewSize, usingRawMode, hardwarePreviewEisActive, zslStreamActive, usingMaxRes50Mp)
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (token != openToken) return
                when {
                    hlg10SessionActive -> {
                        onHlg10Fallback()
                        onError("10-bit HLG10 配置失败，已切回常规模式")
                        openLensInternal(lens, surfaceTexture, allowRaw = false, allowZsl = false, allowMaxRes = false, tryPhysicalBind = usingPhysicalBinding, hlg10Surface = null, overrideOpenId = activeOpenId.takeIf { it != lens.openCameraId })
                    }
                    usingMaxRes50Mp && usingRawMode -> {
                        // Some HALs expose 50MP max-res only on JPEG (not RAW) -> seamlessly fallback to 50MP JPEG!
                        openLensInternal(lens, surfaceTexture, allowRaw = false, allowZsl = false, allowMaxRes = true, tryPhysicalBind = usingPhysicalBinding, hlg10Surface = null)
                    }
                    usingMaxRes50Mp -> {
                        openLensInternal(lens, surfaceTexture, allowRaw = lens.supportsRaw, allowZsl = desiredZslMode, allowMaxRes = false, tryPhysicalBind = usingPhysicalBinding, hlg10Surface = null)
                    }
                    zslStreamActive -> {
                        openLensInternal(lens, surfaceTexture, allowRaw = true, allowZsl = false, allowMaxRes = false, tryPhysicalBind = usingPhysicalBinding, hlg10Surface = null)
                    }
                    usingRawMode -> {
                        openLensInternal(lens, surfaceTexture, allowRaw = false, allowZsl = false, allowMaxRes = false, tryPhysicalBind = usingPhysicalBinding, hlg10Surface = null)
                    }
                    usingPhysicalBinding -> {
                        applyLogicalFallbackZoom(lens.openCameraId, lens)
                        openLensInternal(lens, surfaceTexture, allowRaw = false, allowZsl = false, allowMaxRes = false, tryPhysicalBind = false, hlg10Surface = null)
                    }
                    else -> onError("相机管线配置失败，请切换镜头")
                }
            }
        }

        try {
            val physId = if (usingPhysicalBinding) lens.physicalCameraId else null
            val outputs = mutableListOf<OutputConfiguration>()
            val outPrev = OutputConfiguration(surf).apply {
                if (physId != null) setPhysicalCameraId(physId)
                if (hlg10SessionActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    dynamicRangeProfile = DynamicRangeProfiles.STANDARD
                }
            }
            outputs.add(outPrev)

            if (hlg10SessionActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val recSurf = hlgRecordSurface ?: return
                outputs.add(OutputConfiguration(recSurf).apply {
                    if (physId != null) setPhysicalCameraId(physId)
                    dynamicRangeProfile = DynamicRangeProfiles.HLG10
                })
            } else {
                val capSurf = captureImageReader?.surface ?: return
                outputs.add(OutputConfiguration(capSurf).apply {
                    if (physId != null) setPhysicalCameraId(physId)
                })
            }
            val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, handlerExecutor, stateCb)
            device.createCaptureSession(cfg)
        } catch (e: Exception) {
            onError("创建会话失败: ${e.message}")
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (zslStreamActive && expectedBurstCount == 0) {
                result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { ts ->
                    pendingResults[ts] = result
                    tryMatchRaw(ts)
                }
            }
            result.get(CaptureResult.CONTROL_AF_STATE)?.let { st ->
                lastAfState = st
                if (waitingAfLock && (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                    st == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED)
                ) {
                    waitingAfLock = false
                    val action = pendingAfCapture
                    pendingAfCapture = null
                    action?.invoke()
                }
            }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0L) lastAutoExposureNs = it }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) lastAutoIso = it }
            val now = System.currentTimeMillis()
            if (now - lastIlluminantReportMs > 300L) {
                lastIlluminantReportMs = now
                val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
                if (gains != null && gains.red > 0.1f && gains.blue > 0.1f) {
                    onPreviewIlluminantChanged(((gains.red / gains.blue - 0.55f) / 0.70f).coerceIn(0f, 1f))
                }
            }
        }
    }

    fun updateHybridAe(mode: HybridAeMode, iso: Int, shutterNs: Long) {
        hybridAeMode = mode; manualIso = iso; manualShutterNs = shutterNs
        backgroundHandler.post { applyPreviewRequest() }
    }

    fun updateManualWb(enabled: Boolean, kelvin: Int, tint: Int) {
        manualCctEnabled = enabled; manualKelvin = kelvin.coerceIn(2200, 9000); manualTint = tint.coerceIn(-50, 50)
        backgroundHandler.post { applyPreviewRequest() }
    }

    fun updateManualFocus(enabled: Boolean, diopters: Float) {
        if (enabled) { userTapAfRect = null; userTapAeRect = null; tapAfLockActive = false }
        manualFocusEnabled = enabled; manualFocusDiopters = diopters.coerceAtLeast(0f)
        backgroundHandler.post { applyPreviewRequest() }
    }


    fun updateExposureEv(ev: Float) {
        evCompValue = ev
        backgroundHandler.post { applyPreviewRequest() }
    }

    fun updateZoomRatio(newZoom: Float): Float {
        if (activeLens == null) return 1.0f
        val clamped = newZoom.coerceIn(activeMinZoom, activeMaxZoom)
        zoomRatio = clamped
        backgroundHandler.post { applyPreviewRequest() }
        return clamped
    }

    fun updateFlashMode(mode: FlashMode) {
        flashMode = mode
        backgroundHandler.post { applyPreviewRequest() }
    }

    fun updateStabilizationMode(mode: StabilizationMode, onUpdated: (Boolean) -> Unit) {
        stabilizationMode = mode
        backgroundHandler.post { applyPreviewRequest(); onUpdated(hardwarePreviewEisActive) }
    }

    fun currentZoom(): Float = zoomRatio

    fun focusAt(normX: Float, normY: Float) {
        if (manualFocusEnabled) return // Don't fight user's Manual Focus motor!
        backgroundHandler.post {
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val surf = previewSurface ?: return@post
            val chars = activeChars ?: return@post
            val lens = activeLens ?: return@post
            val sensorRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxAf <= 0 && maxAe <= 0) return@post

            val flip270 = (lens.sensorOrientation == 270)
            val ux = if (flip270) 1f - normY else normY
            val uy = if (lens.isFront) (if (flip270) 1f - normX else normX) else (if (flip270) normX else 1f - normX)
            val sx = (ux * sensorRect.width()).roundToInt().coerceIn(0, sensorRect.width() - 1)
            val sy = (uy * sensorRect.height()).roundToInt().coerceIn(0, sensorRect.height() - 1)
            val half = (minOf(sensorRect.width(), sensorRect.height()) * 0.08f).roundToInt().coerceAtLeast(16)
            val rw = (half * 2).coerceAtMost(sensorRect.width())
            val rh = (half * 2).coerceAtMost(sensorRect.height())
            val left = (sx - half).coerceIn(0, (sensorRect.width() - rw).coerceAtLeast(0))
            val top = (sy - half).coerceIn(0, (sensorRect.height() - rh).coerceAtLeast(0))
            val rect = MeteringRectangle(left, top, rw, rh, MeteringRectangle.METERING_WEIGHT_MAX - 1)
            if (maxAf > 0) {
                userTapAfRect = rect
                tapAfLockActive = true
            }
            if (maxAe > 0) userTapAeRect = rect
            backgroundHandler.removeCallbacks(tapAfReleaseRunnable)
            backgroundHandler.postDelayed(tapAfReleaseRunnable, 5500L)
            runCatching {
                // Cancel any prior AF lock, then lock cleanly with CONTROL_AF_MODE_AUTO on both repeating & trigger!
                if (maxAf > 0) {
                    val cancelReq = buildBasePreviewRequest(device, surf, chars, lens).apply {
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                    }
                    session.capture(cancelReq.build(), null, backgroundHandler)
                }
                val repeating = buildBasePreviewRequest(device, surf, chars, lens)
                session.setRepeatingRequest(repeating.build(), previewCallback, backgroundHandler)
                if (maxAf > 0) {
                    val trigger = buildBasePreviewRequest(device, surf, chars, lens).apply {
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    session.capture(trigger.build(), previewCallback, backgroundHandler)
                }
            }
        }
    }

    private fun applyZoom(builder: CaptureRequest.Builder, chars: CameraCharacteristics, zoom: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { range ->
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(range.lower, range.upper))
                return
            }
        }
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val z = zoom.coerceAtLeast(1.0f)
        val cw = (active.width() / z).roundToInt(); val ch = (active.height() / z).roundToInt()
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect((active.width() - cw) / 2, (active.height() - ch) / 2, (active.width() + cw) / 2, (active.height() + ch) / 2))
    }

    private fun applyFocus(builder: CaptureRequest.Builder, chars: CameraCharacteristics, lens: CameraLensInfo, isVideo: Boolean) {
        if (manualFocusEnabled && lens.supportsManualFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDiopters.coerceIn(0f, lens.minFocusDiopters))
        } else {
            val afMode = when {
                isVideo -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                tapAfLockActive -> CaptureRequest.CONTROL_AF_MODE_AUTO
                else -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
            val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            val tapAf = userTapAfRect
            val tapAe = userTapAeRect
            if (maxAf > 0) {
                if (tapAf != null) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(tapAf))
                } else {
                    // Center-weighted default AF region prevents high-contrast monitors/windows at frame edge from stealing focus!
                    val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    if (active != null) {
                        val cw = (active.width() * 0.36f).roundToInt()
                        val ch = (active.height() * 0.36f).roundToInt()
                        val cx = (active.width() - cw) / 2
                        val cy = (active.height() - ch) / 2
                        builder.set(
                            CaptureRequest.CONTROL_AF_REGIONS,
                            arrayOf(MeteringRectangle(cx, cy, cw, ch, MeteringRectangle.METERING_WEIGHT_MAX / 2))
                        )
                    }
                }
            }
            if (maxAe > 0 && tapAe != null) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(tapAe))
            }
        }
    }

    private fun applyFlash(builder: CaptureRequest.Builder, lens: CameraLensInfo, isStill: Boolean) {
        if (!lens.hasFlash) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            return
        }
        when (flashMode) {
            FlashMode.OFF -> { builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON); builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF) }
            FlashMode.TORCH -> { builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON); builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH) }
            FlashMode.AUTO -> builder.set(CaptureRequest.CONTROL_AE_MODE, if (isStill) CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH else CaptureRequest.CONTROL_AE_MODE_ON)
            FlashMode.ON -> builder.set(CaptureRequest.CONTROL_AE_MODE, if (isStill) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CaptureRequest.CONTROL_AE_MODE_ON)
        }
    }

    private fun applyProExposureAndWb(builder: CaptureRequest.Builder, chars: CameraCharacteristics, lens: CameraLensInfo, isStill: Boolean) {
        val clampedIso = manualIso.coerceIn(lens.isoRange.lower, lens.isoRange.upper)
        val clampedExp = manualShutterNs.coerceIn(lens.exposureRangeNs.lower, lens.exposureRangeNs.upper)
        val priorityModes = if (Build.VERSION.SDK_INT >= 36) chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_PRIORITY_MODES) ?: intArrayOf() else intArrayOf()

        when (hybridAeMode) {
            HybridAeMode.FULL_MANUAL -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
            }
            HybridAeMode.ISO_PRIORITY -> {
                if (Build.VERSION.SDK_INT >= 36 && priorityModes.contains(CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY)) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.CONTROL_AE_PRIORITY_MODE, CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, computeEvSteps(chars))
                } else {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
                }
            }
            HybridAeMode.SHUTTER_PRIORITY -> {
                if (Build.VERSION.SDK_INT >= 36 && priorityModes.contains(CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY)) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.CONTROL_AE_PRIORITY_MODE, CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, computeEvSteps(chars))
                } else {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
                }
            }
            HybridAeMode.AUTO -> {
                if (Build.VERSION.SDK_INT >= 36 && priorityModes.contains(CameraMetadata.CONTROL_AE_PRIORITY_MODE_OFF)) {
                    builder.set(CaptureRequest.CONTROL_AE_PRIORITY_MODE, CameraMetadata.CONTROL_AE_PRIORITY_MODE_OFF)
                }
                applyFlash(builder, lens, isStill)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, computeEvSteps(chars))
            }
        }

        applyWhiteBalance(builder, chars, lens)
    }

    private fun applyWhiteBalance(builder: CaptureRequest.Builder, chars: CameraCharacteristics, lens: CameraLensInfo) {
        if (manualCctEnabled) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            if (Build.VERSION.SDK_INT >= 36 && lens.supportsCctWb) {
                val range = chars.get(CameraCharacteristics.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE)
                val k = range?.let { manualKelvin.coerceIn(it.lower, it.upper) } ?: manualKelvin
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_CCT)
                builder.set(CaptureRequest.COLOR_CORRECTION_COLOR_TEMPERATURE, k)
                builder.set(CaptureRequest.COLOR_CORRECTION_COLOR_TINT, manualTint)
            } else {
                val mired = (1e6f / manualKelvin - 1e6f / 5500f) / 100f
                val rG = exp(0.32 * mired).toFloat().coerceIn(0.6f, 3.5f)
                val bG = exp(-0.42 * mired).toFloat().coerceIn(0.6f, 3.5f)
                val gG = (1.0f - manualTint * 0.004f).coerceIn(0.75f, 1.35f)
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(rG, gG, gG, bG))
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }
    }

    private fun applyHardwareOptics(builder: CaptureRequest.Builder, chars: CameraCharacteristics, isRawStill: Boolean) {
        val hasOis = (chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf())
            .contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
        val hasPrevEis = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
        val hasVidEis = eisModes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)

        when {
            stabilizationMode == StabilizationMode.OFF -> {
                if (hasOis) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                if (!isRawStill) hardwarePreviewEisActive = false
            }
            stabilizationMode == StabilizationMode.OPTICAL || isRawStill || zslStreamActive || !videoModeActive -> {
                // CRITICAL: In Photo mode, keep hardware OIS continuously ON during BOTH preview & capture!
                // Toggling OIS OFF->ON at shutter instant physically jolts the voice-coil motor and blurs the shot!
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                if (hasOis) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                if (!isRawStill) hardwarePreviewEisActive = false
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hasPrevEis -> {
                if (hasOis) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
                hardwarePreviewEisActive = true
            }
            hasVidEis -> {
                if (hasOis) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                hardwarePreviewEisActive = true
            }
            else -> {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                if (hasOis) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                hardwarePreviewEisActive = false
            }
        }

        if ((chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: intArrayOf()).contains(CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)) {
            builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            (chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: intArrayOf()).contains(CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        ) {
            builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        }
    }

    private fun computeEvSteps(chars: CameraCharacteristics): Int {
        val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.333f
        val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-6, 6)
        return (if (step > 1e-4f) (evCompValue / step).roundToInt() else 0).coerceIn(range.lower, range.upper)
    }

    private fun buildBasePreviewRequest(
        device: CameraDevice, surf: Surface, chars: CameraCharacteristics, lens: CameraLensInfo
    ): CaptureRequest.Builder {
        val template = if (hlg10SessionActive) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
        return device.createCaptureRequest(template).apply {
            addTarget(surf)
            if (hlg10SessionActive && hlgRecordSurface != null) addTarget(hlgRecordSurface!!)
            else if (zslStreamActive && captureImageReader != null) {
                addTarget(captureImageReader!!.surface)
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            applyFocus(this, chars, lens, isVideo = hlg10SessionActive)
            applyProExposureAndWb(this, chars, lens, isStill = false)
            applyZoom(this, chars, zoomRatio)
            applyHardwareOptics(this, chars, isRawStill = false)
            if ((chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()).contains(CaptureRequest.EDGE_MODE_OFF)) {
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            }
            if ((chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()).contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)) {
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
            }
        }
    }

    private fun applyPreviewRequest() {
        val d = cameraDevice ?: return; val s = captureSession ?: return
        val sf = previewSurface ?: return; val c = activeChars ?: return; val l = activeLens ?: return
        runCatching { s.setRepeatingRequest(buildBasePreviewRequest(d, sf, c, l).build(), previewCallback, backgroundHandler) }
    }

    fun capturePhoto(mode: RawCaptureMode, jpegOrientation: Int = 90) {
        backgroundHandler.post {
            val device = cameraDevice; val session = captureSession
            val readerSurf = captureImageReader?.surface
            val chars = activeChars; val lens = activeLens
            if (device == null || session == null || readerSurf == null || chars == null || lens == null) {
                onError("相机尚未就绪，请稍后再试")
                return@post
            }

            // Fast ZSL Instant Path (only when not in 50MP max-res mode)
            if (usingRawMode && !usingMaxRes50Mp && zslStreamActive && mode == RawCaptureMode.ZSL_INSTANT && flashMode != FlashMode.ON && zslRing.size >= 2) {
                val snapshots = ArrayList<RawFrameSnapshot>(zslRing.size)
                while (zslRing.isNotEmpty()) {
                    val entry = zslRing.removeFirst()
                    runCatching { snapshots.add(RawFrameSnapshot.copyFromImage(entry.image, entry.result, chars, lens.isFront, zoomRatio, false)) }
                    runCatching { entry.image.close() }
                }
                if (snapshots.isNotEmpty()) { onRawBurstReady(snapshots, true, false, false); return@post }
            }

            // If AF is currently mid-scan on an AF-capable lens, lock focus cleanly (max 380ms) before shooting!
            val afCurrentlyFocused = (lastAfState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                lastAfState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)
            val surf = previewSurface
            if (!manualFocusEnabled && lens.supportsManualFocus && !afCurrentlyFocused && surf != null) {
                val myToken = openToken
                waitingAfLock = true
                pendingAfCapture = {
                    if (openToken == myToken) executeStillCapture(mode, jpegOrientation, unlockAfAfter = !tapAfLockActive)
                }
                runCatching {
                    val afLock = buildBasePreviewRequest(device, surf, chars, lens).apply {
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    session.capture(afLock.build(), previewCallback, backgroundHandler)
                }
                backgroundHandler.postDelayed({
                    if (waitingAfLock && openToken == myToken) {
                        waitingAfLock = false
                        val act = pendingAfCapture
                        pendingAfCapture = null
                        act?.invoke()
                    }
                }, 380L)
                return@post
            }

            executeStillCapture(mode, jpegOrientation)
        }
    }

    private fun sendAfCancelAndResumePreview() {
        val d = cameraDevice ?: return; val s = captureSession ?: return
        val sf = previewSurface ?: return; val c = activeChars ?: return; val l = activeLens ?: return
        runCatching {
            val cancel = buildBasePreviewRequest(d, sf, c, l).apply {
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            }
            s.capture(cancel.build(), null, backgroundHandler)
            s.setRepeatingRequest(buildBasePreviewRequest(d, sf, c, l).build(), previewCallback, backgroundHandler)
        }
    }

    private fun executeStillCapture(mode: RawCaptureMode, jpegOrientation: Int, unlockAfAfter: Boolean = false) {
        val device = cameraDevice; val session = captureSession
        val readerSurf = captureImageReader?.surface
        val chars = activeChars; val lens = activeLens
        if (device == null || session == null || readerSurf == null || chars == null || lens == null) {
            onError("相机尚未就绪，请稍后再试")
            return
        }
        try {
                // Full 50MP mode always captures 1 ultra-high-res frame to unleash 100% sensor safely!
                val isElectronicNd = !usingMaxRes50Mp && (mode == RawCaptureMode.ELECTRONIC_ND)
                val isMfsrMode = !usingMaxRes50Mp && (mode == RawCaptureMode.MFSR_SUPER_RES)
                val targetFrames = when {
                    usingMaxRes50Mp -> 1
                    isElectronicNd -> 12
                    mode == RawCaptureMode.HDR_BURST6 -> 6
                    isMfsrMode -> 4
                    mode == RawCaptureMode.ZSL_INSTANT -> 4
                    else -> 1
                }
                val count = if (usingRawMode && flashMode != FlashMode.ON) targetFrames else 1

                if (usingRawMode) {
                    clearOnDemandBurst()
                    while (zslRing.isNotEmpty()) runCatching { zslRing.removeFirst().image.close() }
                    pendingImages.values.forEach { runCatching { it.close() } }
                    pendingImages.clear(); pendingResults.clear()
                    expectedBurstCount = count
                    activeBurstIsElectronicNd = isElectronicNd
                    activeBurstIsMfsr = isMfsrMode
                    val myBurstId = ++activeBurstId
                    backgroundHandler.postDelayed({
                        if (activeBurstId == myBurstId && expectedBurstCount > 0) {
                            if (burstCollected.isNotEmpty()) dispatchBurstNow()
                            else { clearOnDemandBurst(); onError("RAW 采集超时，请重试") }
                        }
                    }, if (isElectronicNd) 4800L else 3200L)
                }

                val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(readerSurf)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    applyFocus(this, chars, lens, isVideo = false)
                    applyProExposureAndWb(this, chars, lens, isStill = true)
                    applyZoom(this, chars, zoomRatio)
                    applyHardwareOptics(this, chars, isRawStill = usingRawMode)
                    // Unlock 100% Quad-Bayer 50MP Full-Sensor Pixel Mode on Android 12+!
                    val needsMaxPixelMode = usingMaxRes50Mp && (if (usingRawMode) lens.rawUsesMaxPixelModeApi else lens.jpegUsesMaxPixelModeApi)
                    if (needsMaxPixelMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                    }
                    if (usingRawMode) {
                        set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    } else {
                        set(CaptureRequest.JPEG_QUALITY, 96.toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        if ((chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()).contains(CaptureRequest.EDGE_MODE_OFF)) {
                            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                        }
                    }
                }
                val builtReq = reqBuilder.build()
                val cb = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                        if (usingRawMode && expectedBurstCount > 0) {
                            res.get(CaptureResult.SENSOR_TIMESTAMP)?.let { ts -> pendingResults[ts] = res; tryMatchRaw(ts) }
                        }
                    }
                    override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                        if (usingRawMode && expectedBurstCount > 1) {
                            expectedBurstCount--
                            if (burstCollected.size >= expectedBurstCount && burstCollected.isNotEmpty()) dispatchBurstNow()
                        } else if (!usingRawMode || burstCollected.isEmpty()) {
                            clearOnDemandBurst(); onError("拍摄失败，请重试")
                        }
                    }
                    override fun onCaptureSequenceCompleted(s: CameraCaptureSession, sequenceId: Int, frameNumber: Long) {
                        if (unlockAfAfter) sendAfCancelAndResumePreview()
                    }
                    override fun onCaptureSequenceAborted(s: CameraCaptureSession, sequenceId: Int) {
                        if (unlockAfAfter) sendAfCancelAndResumePreview()
                    }
                }

                if (count > 1) {
                    val useExposureBracket = usingRawMode && !isElectronicNd && mode == RawCaptureMode.HDR_BURST6 &&
                        hybridAeMode == HybridAeMode.AUTO && lastAutoExposureNs > 400_000L && lastAutoIso > 0
                    val burstList = if (useExposureBracket && count >= 6) {
                        val baseExp = lastAutoExposureNs.coerceIn(lens.exposureRangeNs.lower, lens.exposureRangeNs.upper)
                        val baseIso = lastAutoIso.coerceIn(lens.isoRange.lower, lens.isoRange.upper)
                        val underExp = (baseExp / 4L).coerceIn(lens.exposureRangeNs.lower, lens.exposureRangeNs.upper)

                        fun makeBracketReq(expNs: Long) = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(readerSurf)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                            set(CaptureRequest.SENSOR_SENSITIVITY, baseIso)
                            applyWhiteBalance(this, chars, lens)
                            applyFocus(this, chars, lens, isVideo = false)
                            applyZoom(this, chars, zoomRatio)
                            applyHardwareOptics(this, chars, isRawStill = true)
                            set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                        }.build()

                        val normalReq = makeBracketReq(baseExp)
                        val highlightReq = makeBracketReq(underExp)

                        listOf(normalReq, normalReq, normalReq, normalReq, highlightReq, highlightReq)
                    } else {
                        List(count) { builtReq }
                    }
                    try { session.captureBurst(burstList, cb, backgroundHandler) }
                    catch (_: Exception) { expectedBurstCount = 1; session.capture(builtReq, cb, backgroundHandler) }
                } else {
                    session.capture(builtReq, cb, backgroundHandler)
                }
            } catch (e: Exception) {
                if (unlockAfAfter) sendAfCancelAndResumePreview()
                clearOnDemandBurst(); onError("触发快门失败: ${e.message}")
            }
    }

    private fun evictStalePendingRaw() {
        while (pendingImages.size > 4) {
            val oldest = pendingImages.keys.minOrNull() ?: break
            pendingImages.remove(oldest)?.let { runCatching { it.close() } }
        }
        while (pendingResults.size > 12) {
            val oldest = pendingResults.keys.minOrNull() ?: break
            pendingResults.remove(oldest)
        }
    }

    private fun tryMatchRaw(ts: Long) {
        evictStalePendingRaw()
        val img = pendingImages[ts] ?: return
        val res = pendingResults[ts] ?: return
        val chars = activeChars ?: return
        val lens = activeLens ?: return
        pendingImages.remove(ts); pendingResults.remove(ts)

        if (expectedBurstCount > 0) {
            val snap = runCatching { RawFrameSnapshot.copyFromImage(img, res, chars, lens.isFront, zoomRatio, usingMaxRes50Mp) }.getOrNull()
            runCatching { img.close() }
            if (snap != null) {
                burstCollected.add(snap)
                if (burstCollected.size >= expectedBurstCount) dispatchBurstNow()
            }
        } else if (zslStreamActive) {
            zslRing.addLast(ZslEntry(img, res))
            while (zslRing.size > ZSL_RING_CAPACITY) runCatching { zslRing.removeFirst().image.close() }
        } else {
            runCatching { img.close() }
        }
    }

    private fun dispatchBurstNow() {
        val frames = burstCollected.toList()
        burstCollected.clear(); expectedBurstCount = 0
        val isNd = activeBurstIsElectronicNd; activeBurstIsElectronicNd = false
        val isMfsr = activeBurstIsMfsr; activeBurstIsMfsr = false
        if (frames.isNotEmpty()) onRawBurstReady(frames, false, isNd, isMfsr)
    }

    private fun clearOnDemandBurst() { expectedBurstCount = 0; burstCollected.clear() }

    private fun clearAllRawQueues() {
        expectedBurstCount = 0; burstCollected.clear()
        while (zslRing.isNotEmpty()) runCatching { zslRing.removeFirst().image.close() }
        pendingImages.values.forEach { runCatching { it.close() } }
        pendingImages.clear(); pendingResults.clear()
    }

    fun close() { backgroundHandler.post { closeInternal() } }

    private fun closeInternal() {
        openToken++; activeBurstId++; zslStreamActive = false; hlg10SessionActive = false; usingMaxRes50Mp = false
        waitingAfLock = false; pendingAfCapture = null; tapAfLockActive = false
        backgroundHandler.removeCallbacks(tapAfReleaseRunnable)
        clearAllRawQueues()
        runCatching { captureSession?.close() }
        runCatching { cameraDevice?.close() }
        runCatching { captureImageReader?.close() }
        runCatching { previewSurface?.release() }
        captureSession = null; cameraDevice = null; captureImageReader = null; previewSurface = null
    }
}
