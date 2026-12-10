package com.hncscam.app.color

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import kotlin.math.abs

data class RawShaderParams(
    val blackLevel: FloatArray,      // 4-channel RGGB black levels
    val whiteLevel: Float,           // White level (e.g. 1023 or 4095)
    val cfaPattern: Int,             // 0:RGGB, 1:GRBG, 2:GBRG, 3:BGGR
    val wbGains: FloatArray,         // vec3 (R, G, B white balance multipliers)
    val camToLinearSrgb: FloatArray  // mat3 in column-major order for GLSL
)

object SensorColorMath {

    // CIE XYZ (D50) -> Linear sRGB (D65) with Bradford chromatic adaptation
    private val XYZ_D50_TO_LINEAR_SRGB = floatArrayOf(
         3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f,  1.9161415f,  0.0334540f,
         0.0719453f, -0.2289914f,  1.4052427f
    )

    fun extractParams(
        chars: CameraCharacteristics,
        result: TotalCaptureResult
    ): RawShaderParams {
        val dynBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val black = if (dynBlack != null && dynBlack.size >= 4) {
            floatArrayOf(dynBlack[0], dynBlack[1], dynBlack[2], dynBlack[3])
        } else {
            val pat = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            if (pat != null) {
                floatArrayOf(
                    pat.getOffsetForIndex(0, 0).toFloat(),
                    pat.getOffsetForIndex(1, 0).toFloat(),
                    pat.getOffsetForIndex(0, 1).toFloat(),
                    pat.getOffsetForIndex(1, 1).toFloat()
                )
            } else {
                floatArrayOf(64f, 64f, 64f, 64f)
            }
        }

        val white = (result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
            ?: 1023).toFloat().coerceAtLeast(255f)

        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0

        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val wbGains = if (neutral != null && neutral.size >= 3) {
            val nr = neutral[0].toFloat().coerceAtLeast(1e-4f)
            val ng = neutral[1].toFloat().coerceAtLeast(1e-4f)
            val nb = neutral[2].toFloat().coerceAtLeast(1e-4f)
            // Normalize G = 1.0 to preserve highlight headroom
            floatArrayOf(ng / nr, 1.0f, ng / nb)
        } else {
            floatArrayOf(1.75f, 1.0f, 1.55f)
        }

        // Prefer ForwardMatrix2 (D65) -> ForwardMatrix1 -> inverted ColorTransform2/1
        val fm = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
            ?: chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)

        val camToXyzD50 = if (fm != null) {
            toRowMajor3x3(fm)
        } else {
            val ct = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
                ?: chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
            if (ct != null) {
                invert3x3(toRowMajor3x3(ct)) ?: identity3x3()
            } else {
                identity3x3()
            }
        }

        val camToSrgbRowMajor = mul3x3(XYZ_D50_TO_LINEAR_SRGB, camToXyzD50)
        // Normalize row sums so neutral [1,1,1] stays neutral [1,1,1] even on quirky HALs
        val normalizedRowMajor = normalizeRows(camToSrgbRowMajor)

        return RawShaderParams(
            blackLevel = black,
            whiteLevel = white,
            cfaPattern = cfa,
            wbGains = wbGains,
            camToLinearSrgb = transposeToColumnMajor(normalizedRowMajor)
        )
    }

    private fun toRowMajor3x3(t: ColorSpaceTransform): FloatArray {
        val out = FloatArray(9)
        for (row in 0..2) {
            for (col in 0..2) {
                out[row * 3 + col] = t.getElement(col, row).toFloat()
            }
        }
        return out
    }

    private fun normalizeRows(m: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0..2) {
            val sum = m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2]
            val scale = if (abs(sum) > 1e-4f) 1.0f / sum else 1.0f
            for (c in 0..2) {
                out[r * 3 + c] = m[r * 3 + c] * scale
            }
        }
        return out
    }

    private fun mul3x3(a: FloatArray, b: FloatArray): FloatArray {
        val c = FloatArray(9)
        for (r in 0..2) {
            for (k in 0..2) {
                var sum = 0f
                for (i in 0..2) sum += a[r * 3 + i] * b[i * 3 + k]
                c[r * 3 + k] = sum
            }
        }
        return c
    }

    private fun invert3x3(m: FloatArray): FloatArray? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]

        val c00 = e * i - f * h
        val c01 = -(d * i - f * g)
        val c02 = d * h - e * g
        val det = a * c00 + b * c01 + c * c02
        if (abs(det) < 1e-6f) return null

        val invDet = 1f / det
        return floatArrayOf(
            c00 * invDet,
            -(b * i - c * h) * invDet,
            (b * f - c * e) * invDet,
            c01 * invDet,
            (a * i - c * g) * invDet,
            -(a * f - c * d) * invDet,
            c02 * invDet,
            -(a * h - b * g) * invDet,
            (a * e - b * d) * invDet
        )
    }

    private fun transposeToColumnMajor(m: FloatArray) = floatArrayOf(
        m[0], m[3], m[6],
        m[1], m[4], m[7],
        m[2], m[5], m[8]
    )

    private fun identity3x3() = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )
}
