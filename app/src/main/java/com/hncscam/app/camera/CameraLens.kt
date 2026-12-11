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
import kotlin.math.abs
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
    MFSR_SUPER_RES("多帧超清"),
    HDR_BURST6("HDR+包围"),
    ZSL_INSTANT("ZSL瞬拍"),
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

data class CameraLensInfo(
    val openCameraId: String,
    val physicalCameraId: String?,
    val fallbackLogicalId: String? = null,
    val characteristicsId: String,
    val role: LensRole,
    val displayTitle: String,
    val isFront: Boolean,
    val aperture: Float,
    val eq35mm: Int,
    val sensorOrientation: Int,
    val minZoom: Float,
    val maxZoom: Float,
    val defaultZoom: Float = 1.0f,
    val isoRange: Range<Int>,
    val exposureRangeNs: Range<Long>,
    val minFocusDiopters: Float,
    val binnedRawSize: Size?,
    val maxResRawSize: Size?,
    val maxResJpegSize: Size?,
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
        val fallbackLogicalId: String?,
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
        val supportsLowLightBoost: Boolean,
        val isDirectOpenable: Boolean
    ) {
        val bestMp: Float get() {
            val s = maxResRaw ?: maxResJpeg ?: binnedRaw ?: binnedJpeg ?: return 0f
            return (s.width.toFloat() * s.height.toFloat()) / 1_000_000f
        }
        fun toLens(role: LensRole, title: String = role.label, defaultZoom: Float = 1.0f, overrideEq: Int = eq35mm) = CameraLensInfo(
            openCameraId = openId, physicalCameraId = physId, fallbackLogicalId = fallbackLogicalId, characteristicsId = charId,
            role = role, displayTitle = title, isFront = isFront, aperture = aperture, eq35mm = overrideEq,
            sensorOrientation = orientation, minZoom = minZoom, maxZoom = maxZoom, defaultZoom = defaultZoom,
            isoRange = isoRange, exposureRangeNs = expRangeNs, minFocusDiopters = minFocusDiopters,
            binnedRawSize = binnedRaw, maxResRawSize = maxResRaw, maxResJpegSize = maxResJpeg,
            binnedJpegSize = binnedJpeg, rawUsesMaxPixelModeApi = rawUsesMaxPixelModeApi,
            jpegUsesMaxPixelModeApi = jpegUsesMaxPixelModeApi, hasFlash = hasFlash,
            supportsOis = supportsOis, supportsHlg10 = supportsHlg10, supportsHybridAe = supportsHybridAe,
            supportsCctWb = supportsCctWb, supportsLowLightBoost = supportsLowLightBoost
        )
    }

    private fun probeOne(
        manager: CameraManager,
        openId: String,
        physId: String?,
        fallbackLogicalId: String?,
        charId: String,
        directOpenable: Boolean
    ): ProbedSensor? {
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

        val maxResMap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        } else null
        val maxMapRaw = if (supportsRaw) maxResMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height } else null
        val maxMapJpeg = maxResMap?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }

        val largestStdRaw = rawSizes?.maxByOrNull { it.width.toLong() * it.height }
        val largestStdJpeg = jpegSizes?.maxByOrNull { it.width.toLong() * it.height }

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
            openId, physId, fallbackLogicalId, charId, facing == CameraCharacteristics.LENS_FACING_FRONT,
            aperture, eq35, orientation, minZoom, maxZoom, isoRange, expRange, minFocus,
            binnedRaw, maxResRaw, maxResJpeg, binnedJpeg, rawUsesMaxApi, jpegUsesMaxApi,
            hasFlash, supportsOis, supportsHlg10, supportsHybridAe, supportsCctWb, supportsLowLightBoost,
            directOpenable
        )
    }

    /**
     * 3-Tier Aggressive Multi-Camera Discovery (specifically engineered for vivo/iQOO OriginOS!):
     *  1. Standard `cameraManager.cameraIdList`
     *  2. Direct brute-force probe of hidden OEM numeric IDs `"0".."20"` (many vivo/Qualcomm HALs omit
     *     auxiliary lenses from `cameraIdList` while still allowing `getCameraCharacteristics("2..6")`!)
     *  3. Nested `physicalCameraIds` inside every logical multi-camera
     *  4. Logical optical zoom fallback (`0.6x 广角`, `3x 长焦`) if OriginOS completely blocks physical aux IDs.
     */
    fun detectAllLenses(manager: CameraManager): List<CameraLensInfo> {
        val listedIds = manager.cameraIdList.toList()
        val seenCharIds = linkedSetOf<String>()
        val discovered = mutableListOf<ProbedSensor>()

        // Tier 1: Officially listed cameras in cameraIdList
        for (id in listedIds) {
            if (seenCharIds.add(id)) {
                probeOne(manager, openId = id, physId = null, fallbackLogicalId = null, charId = id, directOpenable = true)
                    ?.let { discovered.add(it) }
            }
        }

        val primaryRearLogicalId = discovered.firstOrNull { !it.isFront && it.openId == "0" }?.openId
            ?: discovered.firstOrNull { !it.isFront }?.openId

        // Tier 2: Physical sensors nested inside officially listed logical multi-cameras (preferred over unverified brute-force!)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val parents = discovered.filter { !it.isFront && it.physId == null }.toList()
            for (parent in parents) {
                val pChars = runCatching { manager.getCameraCharacteristics(parent.openId) }.getOrNull() ?: continue
                for (pid in pChars.physicalCameraIds) {
                    if (pid in seenCharIds) continue
                    val sensor = probeOne(
                        manager, openId = parent.openId, physId = pid,
                        fallbackLogicalId = parent.openId, charId = pid, directOpenable = false
                    )
                    if (sensor != null) {
                        seenCharIds.add(pid)
                        discovered.add(sensor)
                    }
                }
            }
        }

        // Tier 3: Direct brute-force probe of hidden OEM numeric IDs "0".."20" (with logical fallback if openCamera refuses!)
        for (num in 0..20) {
            val id = num.toString()
            if (id in seenCharIds) continue
            val sensor = probeOne(
                manager, openId = id, physId = null,
                fallbackLogicalId = primaryRearLogicalId, charId = id, directOpenable = true
            )
            if (sensor != null) {
                seenCharIds.add(id)
                discovered.add(sensor)
            }
        }

        val out = mutableListOf<CameraLensInfo>()

        // 1. Front cameras (keep best primary front, plus any extra wide front if present!)
        val fronts = discovered.filter { it.isFront }
            .sortedByDescending { (if (it.isDirectOpenable) 1000f else 0f) + it.bestMp }
        val keptFronts = mutableListOf<ProbedSensor>()
        for (f in fronts) {
            if (keptFronts.none { abs(it.eq35mm - f.eq35mm) <= 3 && abs(it.bestMp - f.bestMp) < 2f }) {
                keptFronts.add(f)
                val title = if (keptFronts.size == 1) "前摄" else "前摄 ${f.eq35mm}mm"
                out.add(f.toLens(LensRole.FRONT, title = title))
            }
        }

        // 2. Rear cameras: identify Main, then expose EVERY unique physical rear lens!
        val rears = discovered.filter { !it.isFront }
        if (rears.isNotEmpty()) {
            val main = rears.firstOrNull { it.openId == "0" && it.physId == null }
                ?: rears.filter { it.eq35mm in 20..36 }
                    .maxByOrNull { (if (it.binnedRaw != null) 1000f else 0f) + it.bestMp }
                ?: rears.maxByOrNull { (if (it.binnedRaw != null) 1000f else 0f) + it.bestMp }!!
            out.add(main.toLens(LensRole.MAIN, title = "主摄"))

            // Deduplicate other physical rear lenses (skip logical duplicates of Main with identical eq35mm & aperture)
            val otherRears = rears.filter { it.charId != main.charId }
                .sortedWith(compareBy<ProbedSensor> { !it.isDirectOpenable }.thenBy { it.eq35mm })

            val uniqueAux = mutableListOf<ProbedSensor>()
            for (s in otherRears) {
                val dupMain = abs(s.eq35mm - main.eq35mm) <= 2 && abs(s.aperture - main.aperture) < 0.15f && abs(s.bestMp - main.bestMp) < 4f
                if (dupMain) continue
                val dupAux = uniqueAux.any { abs(it.eq35mm - s.eq35mm) <= 2 && abs(it.aperture - s.aperture) < 0.15f }
                if (!dupAux) uniqueAux.add(s)
            }

            var hasUw = false
            var hasTele = false
            var hasMacro = false
            var teleCount = 0

            for (s in uniqueAux) {
                when {
                    s.eq35mm <= 20 && s.bestMp >= 4f -> {
                        val title = if (!hasUw) "广角" else "超广角 ${s.eq35mm}mm"
                        hasUw = true
                        out.add(s.toLens(LensRole.ULTRA_WIDE, title = title))
                        // iQOO 15 50MP AF Ultra-Wide also acts as high-res Super-Macro!
                        if (!hasMacro && s.minFocusDiopters >= 4.5f) {
                            hasMacro = true
                            val z = 1.6f.coerceAtMost(s.maxZoom)
                            out.add(s.toLens(LensRole.MACRO, title = "微距", defaultZoom = z, overrideEq = (s.eq35mm * z).roundToInt()))
                        }
                    }
                    s.eq35mm >= 44 && s.bestMp >= 4f -> {
                        teleCount++
                        hasTele = true
                        val mult = (s.eq35mm.toFloat() / main.eq35mm.coerceAtLeast(18)).roundToInt().coerceAtLeast(2)
                        val title = if (teleCount == 1) "长焦 ${mult}x" else "长焦 ${s.eq35mm}mm"
                        out.add(s.toLens(LensRole.TELEPHOTO, title = title))
                    }
                    s.minFocusDiopters >= 9.5f || (s.bestMp in 1.5f..6.0f && s.eq35mm in 18..60) -> {
                        if (!hasMacro) {
                            hasMacro = true
                            out.add(s.toLens(LensRole.MACRO, title = "微距"))
                        }
                    }
                    else -> {
                        // Expose any additional real physical sensor (e.g., 35mm / 50mm portrait prime)
                        val role = if (s.eq35mm > main.eq35mm) LensRole.TELEPHOTO else LensRole.MAIN
                        out.add(s.toLens(role, title = "镜头 ${s.eq35mm}mm"))
                    }
                }
            }

            // Tier 4: Logical Optical Zoom Fallback on Camera 0 if OriginOS completely hid physical aux IDs!
            if (!hasUw && main.minZoom <= 0.80f) {
                val uwEq = (main.eq35mm * main.minZoom).roundToInt().coerceIn(11, 19)
                out.add(main.toLens(LensRole.ULTRA_WIDE, title = "广角 (0.6x)", defaultZoom = main.minZoom, overrideEq = uwEq))
            }
            if (!hasTele && main.maxZoom >= 3.0f) {
                // On iQOO 15, setting CONTROL_ZOOM_RATIO = 3.0x on Camera 0 switches HAL to the 3x IMX882 Periscope!
                val teleEq = (main.eq35mm * 3f).roundToInt()
                out.add(main.toLens(LensRole.TELEPHOTO, title = "长焦 (3x)", defaultZoom = 3.0f, overrideEq = teleEq))
            }
        }

        return out.sortedWith(compareBy<CameraLensInfo> { it.role.sortOrder }.thenBy { it.eq35mm })
    }
}
