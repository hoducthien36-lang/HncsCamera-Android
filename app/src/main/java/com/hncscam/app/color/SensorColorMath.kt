package com.hncscam.app.color

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import kotlin.math.abs

data class RawShaderParams(
    val blackLevel: FloatArray,           // 4-channel RGGB black level
    val whiteLevel: Float,                // White level (e.g. 1023 or 4095)
    val cfaPattern: Int,                  // 0:RGGB, 1:GRBG, 2:GBRG, 3:BGGR
    val wbGains: FloatArray,              // vec3 (R, G, B) normalized so G = 1
    val exposureGain: Float,              // CONTROL_POST_RAW_SENSITIVITY_BOOST / 100
    val noiseS: Float,                    // Poisson shot-noise slope S in sigma^2(x) = S*x + O
    val noiseO: Float,                    // Gaussian read-noise offset O in sigma^2(x) = S*x + O
    val illuminantDayWeight: Float,       // 0.0 = 2856K Tungsten, 1.0 = 6504K Daylight (mired-interpolated!)
    val camToProPhotoColMajor: FloatArray // Camera WB RGB -> Linear ProPhoto RGB (D50, CAT16-adapted)
)

object SensorColorMath {

    // Exact CIE XYZ (D50) -> Linear ProPhoto RGB (ROMM RGB, D50)
    private val XYZ_D50_TO_PROPHOTO = floatArrayOf(
         1.345956f, -0.255610f, -0.051112f,
        -0.544597f,  1.508161f,  0.020535f,
         0.000000f,  0.000000f,  1.211845f
    )

    // Exact CIECAM16 CAT16 Chromatic Adaptation Matrix (Li et al. 2017 / darktable color calibration)
    private val CAT16 = floatArrayOf(
         0.401288f,  0.650173f, -0.051461f,
        -0.250268f,  1.204414f,  0.045854f,
        -0.002079f,  0.048952f,  0.953127f
    )
    private val CAT16_INV = floatArrayOf(
         1.862068f, -1.011255f,  0.149187f,
         0.387527f,  0.621447f, -0.008974f,
        -0.015841f, -0.034123f,  1.049964f
    )
    private val D50_XYZ = floatArrayOf(0.96422f, 1.00000f, 0.82521f)

    fun extractParams(chars: CameraCharacteristics, result: TotalCaptureResult): RawShaderParams {
        val black = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.takeIf { it.size >= 4 }
            ?: chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { pat ->
                floatArrayOf(
                    pat.getOffsetForIndex(0, 0).toFloat(), pat.getOffsetForIndex(1, 0).toFloat(),
                    pat.getOffsetForIndex(0, 1).toFloat(), pat.getOffsetForIndex(1, 1).toFloat()
                )
            } ?: floatArrayOf(64f, 64f, 64f, 64f)

        val white = (result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
            ?: 1023).toFloat().coerceAtLeast(255f)

        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0

        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val neutralVec = if (neutral != null && neutral.size >= 3) {
            floatArrayOf(
                neutral[0].toFloat().coerceAtLeast(1e-4f),
                neutral[1].toFloat().coerceAtLeast(1e-4f),
                neutral[2].toFloat().coerceAtLeast(1e-4f)
            )
        } else {
            floatArrayOf(0.57f, 1.0f, 0.65f)
        }
        val wbGains = floatArrayOf(neutralVec[1] / neutralVec[0], 1f, neutralVec[1] / neutralVec[2])

        val boostPct = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        val exposureGain = (boostPct / 100f).coerceIn(0.5f, 6.0f)

        // Extract exact hardware Poisson-Gaussian noise model: sigma^2(x) = S * x + O
        val (noiseS, noiseO) = extractNoiseModel(result)

        val sceneCct = estimateCct(chars, neutralVec)
        // Exact mired interpolation weight between 2856K Tungsten (0.0) and 6504K Daylight (1.0)
        val mTung = 1e6f / 2856f; val mDay = 1e6f / 6504f; val mScene = 1e6f / sceneCct
        val illuminantDayWeight = ((mTung - mScene) / (mTung - mDay)).coerceIn(0f, 1f)

        val camToXyzD50 = computeCamToXyzD50(chars, neutralVec, wbGains)
        val camToProPhoto = normalizeRows(mul3x3(XYZ_D50_TO_PROPHOTO, camToXyzD50))

        return RawShaderParams(black, white, cfa, wbGains, exposureGain, noiseS, noiseO, illuminantDayWeight, transpose(camToProPhoto))
    }

    private fun extractNoiseModel(result: TotalCaptureResult): Pair<Float, Float> {
        val profile = result.get(CaptureResult.SENSOR_NOISE_PROFILE)
        if (profile != null && profile.isNotEmpty()) {
            var sumS = 0.0
            var sumO = 0.0
            var count = 0
            for (pair in profile) {
                val s = pair.first
                val o = pair.second
                if (s.isFinite() && o.isFinite() && s >= 0.0 && o >= 0.0) {
                    sumS += s
                    sumO += o
                    count++
                }
            }
            if (count > 0) {
                val avgS = (sumS / count).toFloat().coerceIn(1e-6f, 0.08f)
                val avgO = (sumO / count).toFloat().coerceIn(1e-7f, 0.01f)
                return Pair(avgS, avgO)
            }
        }
        // Calibrated fallback from sensor ISO sensitivity if HAL omits SENSOR_NOISE_PROFILE
        val iso = (result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 400).toFloat().coerceIn(50f, 12800f)
        val scale = iso / 400f
        return Pair((0.00055f * scale).coerceIn(1e-5f, 0.05f), (0.000018f * scale * scale).coerceIn(1e-6f, 0.008f))
    }

    private fun computeCamToXyzD50(chars: CameraCharacteristics, neutral: FloatArray, wbGains: FloatArray): FloatArray {
        val fm1 = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)?.let(::toRowMajor)
        val fm2 = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)?.let(::toRowMajor)
        val t1 = illuminantKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1))
        val t2 = illuminantKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt())
        val sceneCct = estimateCct(chars, neutral)
        val m1 = 1e6f / t1; val m2 = 1e6f / t2; val ms = 1e6f / sceneCct
        val w = if (abs(m2 - m1) > 1f) ((ms - m1) / (m2 - m1)).coerceIn(0f, 1f) else 1f

        if (fm1 != null && fm2 != null) {
            return FloatArray(9) { i -> fm1[i] * (1f - w) + fm2[i] * w }
        }
        if (fm2 != null) return fm2
        if (fm1 != null) return fm1

        // Full DNG 1.7 CalibrationMatrix + ColorMatrix + CAT16 Chromatic Adaptation fallback
        val ct1 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let(::toRowMajor)
        val ct2 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.let(::toRowMajor)
        val cm = when {
            ct1 != null && ct2 != null -> FloatArray(9) { i -> ct1[i] * (1f - w) + ct2[i] * w }
            ct2 != null -> ct2
            ct1 != null -> ct1
            else -> null
        }
        if (cm != null) {
            val cal1 = chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)?.let(::toRowMajor)
            val cal2 = chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)?.let(::toRowMajor)
            val cal = when {
                cal1 != null && cal2 != null -> FloatArray(9) { i -> cal1[i] * (1f - w) + cal2[i] * w }
                cal2 != null -> cal2
                cal1 != null -> cal1
                else -> IDENTITY
            }
            val xyzToCamRaw = mul3x3(cal, cm)
            val camRawToXyz = invert3x3(xyzToCamRaw)
            if (camRawToXyz != null) {
                val sceneWhiteXyz = mulVec3(camRawToXyz, neutral)
                val ca = cat16Adapt(sceneWhiteXyz, D50_XYZ)
                val invWb = floatArrayOf(1f / wbGains[0], 0f, 0f, 0f, 1f / wbGains[1], 0f, 0f, 0f, 1f / wbGains[2])
                return mul3x3(mul3x3(ca, camRawToXyz), invWb)
            }
        }
        return IDENTITY
    }

    private fun cat16Adapt(srcWhiteXyz: FloatArray, dstWhiteXyz: FloatArray): FloatArray {
        val srcCone = mulVec3(CAT16, srcWhiteXyz)
        val dstCone = mulVec3(CAT16, dstWhiteXyz)
        val diag = floatArrayOf(
            if (abs(srcCone[0]) > 1e-5f) dstCone[0] / srcCone[0] else 1f, 0f, 0f,
            0f, if (abs(srcCone[1]) > 1e-5f) dstCone[1] / srcCone[1] else 1f, 0f,
            0f, 0f, if (abs(srcCone[2]) > 1e-5f) dstCone[2] / srcCone[2] else 1f
        )
        return mul3x3(mul3x3(CAT16_INV, diag), CAT16)
    }

    private fun estimateCct(chars: CameraCharacteristics, neutral: FloatArray): Float {
        val ct = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
            ?: chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
            ?: return 5500f
        val invCt = invert3x3(toRowMajor(ct)) ?: return 5500f
        val xyz = mulVec3(invCt, neutral)
        val sum = xyz[0] + xyz[1] + xyz[2]
        if (sum <= 1e-5f) return 5500f
        val x = xyz[0] / sum; val y = xyz[1] / sum
        val denom = 0.1858f - y
        if (abs(denom) < 1e-4f) return 5500f
        val n = (x - 0.3320f) / denom
        return (449f * n * n * n + 3525f * n * n + 6823.3f * n + 5520.33f).coerceIn(2200f, 9500f)
    }

    private fun illuminantKelvin(code: Int?): Float = when (code) {
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A,
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN -> 2856f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT -> 4200f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> 5003f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT,
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55 -> 5503f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65 -> 6504f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75 -> 7504f
        else -> 5500f
    }

    private val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private fun toRowMajor(t: ColorSpaceTransform) = FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }
    private fun normalizeRows(m: FloatArray) = FloatArray(9) { i ->
        val r = (i / 3) * 3; val s = m[r] + m[r + 1] + m[r + 2]
        if (abs(s) > 1e-4f) m[i] / s else m[i]
    }
    private fun mul3x3(a: FloatArray, b: FloatArray) = FloatArray(9) { i ->
        val r = (i / 3) * 3; val c = i % 3
        a[r] * b[c] + a[r + 1] * b[c + 3] + a[r + 2] * b[c + 6]
    }
    private fun mulVec3(m: FloatArray, v: FloatArray) = floatArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )
    private fun invert3x3(m: FloatArray): FloatArray? {
        val c00 = m[4] * m[8] - m[5] * m[7]
        val c01 = -(m[3] * m[8] - m[5] * m[6])
        val c02 = m[3] * m[7] - m[4] * m[6]
        val det = m[0] * c00 + m[1] * c01 + m[2] * c02
        if (abs(det) < 1e-6f) return null
        val inv = 1f / det
        return floatArrayOf(
            c00 * inv, -(m[1] * m[8] - m[2] * m[7]) * inv, (m[1] * m[5] - m[2] * m[4]) * inv,
            c01 * inv,  (m[0] * m[8] - m[2] * m[6]) * inv, -(m[0] * m[5] - m[2] * m[3]) * inv,
            c02 * inv, -(m[0] * m[7] - m[1] * m[6]) * inv, (m[0] * m[4] - m[1] * m[3]) * inv
        )
    }
    private fun transpose(m: FloatArray) = floatArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8])
}
