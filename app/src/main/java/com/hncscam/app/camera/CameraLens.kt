package com.hncscam.app.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Build
import android.util.Range
import android.util.Size
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class LensRole(val label: String, val sortOrder: Int) {
    FRONT("前摄", 0),
    ULTRA_WIDE("广角", 1),
    MACRO("微距", 2),
    MAIN("主摄", 3),
    TELEPHOTO("长焦", 4)
}

enum class RawCaptureMode(val label: String) {
    ZSL_INSTANT("ZSL瞬拍"),
    HDR_BURST6("HDR+包围"),
    ELECTRONIC_ND("电子ND"),
    SINGLE_RAW("单帧RAW");

    fun next(): RawCaptureMode = entries[(ordinal + 1) % entries.size]
}

enum class VideoColorProfile(val label: String) {
    GRADED_4K("4K 调色"),
    HLG10_HDR("10-bit HLG"),
    APV_MASTER("APV 母带"),
    CINEMA_LOG("Cinema Log");

    fun next(): VideoColorProfile = entries[(ordinal + 1) % entries.size]
}

enum class HybridAeMode(val label: String) {
    AUTO("自动"),
    ISO_PRIORITY("ISO优先"),
    SHUTTER_PRIORITY("快门优先"),
    FULL_MANUAL("全手动 M");

    fun next(): HybridAeMode = entries[(ordinal + 1) % entries.size]
}

enum class StabilizationMode(val label: String) {
    HYBRID("防抖:超级"),
    OPTICAL("防抖:光学"),
    OFF("防抖:关");

    fun next(): StabilizationMode = entries[(ordinal + 1) % entries.size]
}

enum class FlashMode(val label: String) {
    OFF("闪光:关"),
    AUTO("闪光:自动"),
    ON("闪光:开"),
    TORCH("闪光:常亮");

    fun next(): FlashMode = entries[(ordinal + 1) % entries.size]
}

/**
 * Full 100% hardware telemetry descriptor for every individual physical sensor on the device.
 */
data class CameraLensInfo(
    val openCameraId: String,          // Camera ID passed to CameraManager.openCamera()
    val physicalCameraId: String?,     // Non-null when binding a physical sensor inside a logical multi-camera!
    val characteristicsId: String,     // Exact ID for reading this sensor's native CameraCharacteristics & ForwardMatrix
    val role: LensRole,
    val isFront: Boolean,
    val aperture: Float,               // Real optical f-number (e.g. f/1.88, f/2.65)
    val eq35mm: Int,                   // True 35mm equivalent focal length
    val sensorOrientation: Int,
    val minZoom: Float,
    val maxZoom: Float,
    val defaultZoom: Float = 1.0f,
    val isoRange: Range<Int>,          // Exact hardware ISO range of THIS sensor
    val exposureRangeNs: Range<Long>,  // Exact hardware shutter range of THIS sensor
    val minFocusDiopters: Float,       // 0 = fixed focus; >0 = true Manual Focus motor limit (diopters = 1/m)
    val binnedRawSize: Size?,          // Standard high-speed RAW_SENSOR size (e.g. 4096x3072 12.5MP)
    val maxResRawSize: Size?,          // 100% Maximum Resolution RAW_SENSOR (e.g. 8192x6144 50MP, API 31+)
    val maxResJpegSize: Size?,         // 100% Maximum Resolution JPEG (e.g. 8192x6144 50MP, API 31+)
    val binnedJpegSize: Size?,
    val rawUsesMaxPixelModeApi: Boolean,
    val jpegUsesMaxPixelModeApi: Boolean,
    val hasFlash: Boolean,
    val supportsOis: Boolean,
    val supportsHlg10: Boolean,
    val supportsHybridAe: Boolean,
    val supportsCctWb: Boolean,
    val supportsLowLightBoost: Boolean
) {
    val supportsRaw: Boolean get() = binnedRawSize != null || maxResRawSize != null
    val fullSensorMp: Int get() {
        val sz = maxResRawSize ?: maxResJpegSize ?: binnedRawSize ?: binnedJpegSize ?: return 12
        return ((sz.width.toLong() * sz.height.toLong()) / 1_000_000.0).roundToInt().coerceAtLeast(1)
    }
    val binnedMp: Int get() {
        val sz = binnedRawSize ?: binnedJpegSize ?: return fullSensorMp
        return ((sz.width.toLong() * sz.height.toLong()) / 1_000_000.0).roundToInt().coerceAtLeast(1)
    }
    val hasDistinctFullResMode: Boolean get() = fullSensorMp > binnedMp + 4
    val supportsManualFocus: Boolean get() = minFocusDiopters > 0.2f
}

object CameraLensDetector {

    private data class ProbedSensor(
        val openId: String,
        val physId: String?,
        val charId: String,
        val isFront: Boolean,
        val aperture: Float,
        val eq35mm: Int,
        val orientation: Int,
        val minZoom: Float,
        val maxZoom: Float,
        val isoRange: Range<Int>,
        val expRangeNs: Range<Long>,
        val minFocusDiopters: Float,
        val binnedRaw: Size?,
        val maxResRaw: Size?,
        val maxResJpeg: Size?,
        val binnedJpeg: Size?,
        val rawUsesMaxPixelModeApi: Boolean,
        val jpegUsesMaxPixelModeApi: Boolean,
        val hasFlash: Boolean,
        val supportsOis: Boolean,
        val supportsHlg10: Boolean,
        val supportsHybridAe: Boolean,
        val supportsCctWb: Boolean,
        val supportsLowLightBoost: Boolean
    ) {
        val bestMp: Float get() {
            val s = maxResRaw ?: maxResJpeg ?: binnedRaw ?: binnedJpeg ?: return 0f
            return (s.width.toFloat() * s.height.toFloat()) / 1_000_000f
        }
        fun toLens(role: LensRole, defaultZoom: Float = 1.0f, overrideEq: Int = eq35mm) = CameraLensInfo(
            openCameraId = openId, physicalCameraId = physId, characteristicsId = charId,
            role = role, isFront = isFront, aperture = aperture, eq35mm = overrideEq,
            sensorOrientation = orientation, minZoom = minZoom, maxZoom = maxZoom, defaultZoom = defaultZoom,
            isoRange = isoRange, exposureRangeNs = expRangeNs, minFocusDiopters = minFocusDiopters,
            binnedRawSize = binnedRaw, maxResRawSize = maxResRaw, maxResJpegSize = maxResJpeg,
            binnedJpegSize = binnedJpeg, rawUsesMaxPixelModeApi = rawUsesMaxPixelModeApi, jpegUsesMaxPixelModeApi = jpegUsesMaxPixelModeApi,
            hasFlash = hasFlash, supportsOis = supportsOis, supportsHlg10 = supportsHlg10,
            supportsHybridAe = supportsHybridAe, supportsCctWb = supportsCctWb, supportsLowLightBoost = supportsLowLightBoost
        )
    }

    private fun probeOne(manager: CameraManager, openId: String, physId: String?, charId: String): ProbedSensor? {
        val chars = runCatching { manager.getCameraCharacteristics(charId) }.getOrNull() ?: return null
        val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return null
        if (facing != CameraCharacteristics.LENS_FACING_BACK && facing != CameraCharacteristics.LENS_FACING_FRONT) return null

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        if (map.getOutputSizes(SurfaceTexture::class.java).isNullOrEmpty()) return null

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val isMonoOnly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME) &&
            !caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
        if (isMonoOnly) return null

        val supportsRaw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val rawSizes = if (supportsRaw) map.getOutputSizes(ImageFormat.RAW_SENSOR) else null
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)

        // Probe Android 12+ Maximum Resolution Sensor Map (unlocks true 50MP Quad-Bayer sensors!)
        val maxResMap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        } else null
        val maxMapRaw = if (supportsRaw) maxResMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height } else null
        val maxMapJpeg = maxResMap?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }

        val largestStdRaw = rawSizes?.maxByOrNull { it.width.toLong() * it.height }
        val largestStdJpeg = jpegSizes?.maxByOrNull { it.width.toLong() * it.height }

        // Standard binned fast size (~12-16MP) vs Full 100% Sensor Size (up to 50MP+!)
        val binnedRaw = rawSizes?.filter { it.width <= 4608 && it.height <= 3500 }?.maxByOrNull { it.width.toLong() * it.height } ?: largestStdRaw
        val binnedJpeg = jpegSizes?.filter { it.width <= 4608 && it.height <= 3500 }?.maxByOrNull { it.width.toLong() * it.height } ?: largestStdJpeg

        val rawUsesMaxApi = (maxMapRaw != null)
        val jpegUsesMaxApi = (maxMapJpeg != null)
        val maxResRaw = maxMapRaw ?: largestStdRaw
        val maxResJpeg = maxMapJpeg ?: largestStdJpeg

        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.5f
        val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val diag = if (sensorSize != null && sensorSize.width > 0f && sensorSize.height > 0f) {
            hypot(sensorSize.width.toDouble(), sensorSize.height.toDouble()).toFloat()
        } else 7.2f
        val eq35 = (focal * (43.27f / diag)).roundToInt().coerceIn(10, 400)
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(50, 6400)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 1_000_000_000L)

        val (minZoom, maxZoom) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                ?.let { it.lower.coerceIn(0.4f, 1.0f) to it.upper.coerceIn(1.0f, 30.0f) }
                ?: (1.0f to (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f).coerceIn(1f, 30f))
        } else {
            1.0f to (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f).coerceIn(1f, 30f)
        }

        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val supportsOis = (chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf())
            .contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val supportsHlg10 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT) &&
            (chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                ?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true)
        val supportsHybridAe = Build.VERSION.SDK_INT >= 36 &&
            (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_PRIORITY_MODES)
                ?.any { it != CameraMetadata.CONTROL_AE_PRIORITY_MODE_OFF } == true)
        val supportsCctWb = Build.VERSION.SDK_INT >= 36 &&
            (chars.get(CameraCharacteristics.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE) != null)
        val supportsLowLightBoost = Build.VERSION.SDK_INT >= 35 &&
            (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
                ?.contains(CameraMetadata.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY) == true)

        return ProbedSensor(
            openId, physId, charId, facing == CameraCharacteristics.LENS_FACING_FRONT,
            aperture, eq35, orientation, minZoom, maxZoom, isoRange, expRange, minFocus,
            binnedRaw, maxResRaw, maxResJpeg, binnedJpeg, rawUsesMaxApi, jpegUsesMaxApi,
            hasFlash, supportsOis, supportsHlg10, supportsHybridAe, supportsCctWb, supportsLowLightBoost
        )
    }

    /**
     * Discovers every real physical & logical sensor on the phone (including physical lenses
     * nested inside a logical multi-camera!) and maps them into the 5 clean roles:
     * 前摄 / 广角 / 微距 / 主摄 / 长焦. Absent lenses are strictly omitted.
     */
    fun detectAllLenses(manager: CameraManager): List<CameraLensInfo> {
        val topLevel = manager.cameraIdList.mapNotNull { id -> probeOne(manager, id, null, id) }
        val topIds = manager.cameraIdList.toSet()

        // Also probe physical sensors hidden inside logical multi-cameras (vivo / iQOO / Xiaomi / Samsung!)
        val nestedPhysical = mutableListOf<ProbedSensor>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            for (parent in topLevel.filter { !it.isFront }) {
                val pChars = runCatching { manager.getCameraCharacteristics(parent.openId) }.getOrNull() ?: continue
                for (pid in pChars.physicalCameraIds) {
                    if (pid in topIds) continue // Already exposed directly at top level
                    probeOne(manager, openId = parent.openId, physId = pid, charId = pid)?.let { nestedPhysical.add(it) }
                }
            }
        }

        val all = topLevel + nestedPhysical
        val result = linkedMapOf<LensRole, CameraLensInfo>()

        // 1. 前摄 (Front Sensor)
        all.filter { it.isFront }
            .maxByOrNull { (if (it.physId == null) 500f else 0f) + it.bestMp }
            ?.let { result[LensRole.FRONT] = it.toLens(LensRole.FRONT) }

        val rearTop = topLevel.filter { !it.isFront }
        val rearAll = all.filter { !it.isFront }
        if (rearAll.isNotEmpty()) {
            // 2. 主摄 (Main Sensor): prefer top-level id=="0" or 20..36mm with RAW & highest MP
            val main = rearTop.firstOrNull { it.openId == "0" }
                ?: rearAll.filter { it.eq35mm in 20..36 }
                    .maxByOrNull { (if (it.binnedRaw != null) 1000f else 0f) + it.bestMp }
                ?: rearAll.maxByOrNull { (if (it.binnedRaw != null) 1000f else 0f) + it.bestMp }!!
            result[LensRole.MAIN] = main.toLens(LensRole.MAIN)

            val others = rearAll.filter { it.charId != main.charId }

            // 3. 广角 (Ultra-Wide): direct physical UW sensor <= 20mm (unlocks UW RAW + 50MP!), else logical zoom <0.78x
            val uw = others.filter { it.eq35mm <= 20 && it.bestMp >= 4f }
                .sortedWith(compareBy<ProbedSensor> { it.physId != null }.thenBy { it.eq35mm })
                .firstOrNull()
            if (uw != null) {
                result[LensRole.ULTRA_WIDE] = uw.toLens(LensRole.ULTRA_WIDE)
            } else if (main.minZoom <= 0.78f) {
                val uwEq = (main.eq35mm * main.minZoom).roundToInt().coerceIn(11, 19)
                result[LensRole.ULTRA_WIDE] = main.toLens(LensRole.ULTRA_WIDE, defaultZoom = main.minZoom, overrideEq = uwEq)
            }

            // 4. 长焦 (Telephoto): direct physical optical tele >= 44mm (unlocks IMX882 3x RAW + 50MP!)
            val tele = others.filter { it.eq35mm >= 44 && it.bestMp >= 4f }
                .sortedWith(compareBy<ProbedSensor> { it.physId != null }.thenByDescending { it.eq35mm })
                .firstOrNull()
            if (tele != null) {
                result[LensRole.TELEPHOTO] = tele.toLens(LensRole.TELEPHOTO)
            }

            // 5. 微距 (Macro): dedicated macro sensor OR AF Ultra-Wide Super-Macro (iQOO 15 50MP AF UW!)
            val used = setOfNotNull(main.charId, uw?.charId, tele?.charId)
            val macro = others.filter { it.charId !in used }
                .firstOrNull { it.minFocusDiopters >= 9.5f || (it.bestMp in 1.5f..5.5f && it.eq35mm in 20..60) }
            if (macro != null) {
                result[LensRole.MACRO] = macro.toLens(LensRole.MACRO)
            } else if (uw != null && uw.minFocusDiopters >= 4.5f) {
                val z = 1.6f.coerceAtMost(uw.maxZoom)
                result[LensRole.MACRO] = uw.toLens(LensRole.MACRO, defaultZoom = z, overrideEq = (uw.eq35mm * z).roundToInt())
            }
        }

        return result.values.sortedBy { it.role.sortOrder }
    }
}
