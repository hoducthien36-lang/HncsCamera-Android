package com.hncscam.app.color

import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

data class SigmoidParams(
    val middleGrey: Float = 0.1845f,
    val filmFogA: Float,
    val filmPowerP: Float,
    val paperPowerQ: Float,
    val preserveHue: Float,
    val insetColMajor: FloatArray,
    val outsetColMajor: FloatArray,
    val vignette: Float,
    val grain: Float,
    val shadowTintRgb: FloatArray,
    val highlightTintRgb: FloatArray
)

object DarktableSigmoid {

    private const val MIDDLE_GREY = 0.1845
    private val SRGB_R = doubleArrayOf(0.6400, 0.3300)
    private val SRGB_G = doubleArrayOf(0.3000, 0.6000)
    private val SRGB_B = doubleArrayOf(0.1500, 0.0600)
    private val D65_W  = doubleArrayOf(0.312713, 0.329016)
    private val M_SRGB_TO_XYZ = primariesToXyz(SRGB_R, SRGB_G, SRGB_B, D65_W)
    private val M_XYZ_TO_SRGB = invert3x3(M_SRGB_TO_XYZ)

    fun solve(
        contrast: Double,
        skew: Double,
        preserveHue: Double,
        attenRgb: DoubleArray,
        rotDegRgb: DoubleArray,
        purityRecovery: Double,
        vignette: Float = 0f,
        grain: Float = 0f,
        shadowTintRgb: FloatArray = floatArrayOf(0f, 0f, 0f),
        highlightTintRgb: FloatArray = floatArrayOf(0f, 0f, 0f)
    ): SigmoidParams {
        val q = 10.0.pow(-skew)
        val a = MIDDLE_GREY.pow(-1.0 / q) - 1.0
        val p = contrast / (q * (1.0 - MIDDLE_GREY.pow(1.0 / q)))

        val rIn = adjustPrimary(SRGB_R, attenRgb[0], rotDegRgb[0])
        val gIn = adjustPrimary(SRGB_G, attenRgb[1], rotDegRgb[1])
        val bIn = adjustPrimary(SRGB_B, attenRgb[2], rotDegRgb[2])
        val mInXyz = primariesToXyz(rIn, gIn, bIn, D65_W)
        val mInset = mul3x3(M_XYZ_TO_SRGB, mInXyz)

        val rem = 1.0 - purityRecovery
        val rRem = adjustPrimary(SRGB_R, attenRgb[0] * rem, 0.0)
        val gRem = adjustPrimary(SRGB_G, attenRgb[1] * rem, 0.0)
        val bRem = adjustPrimary(SRGB_B, attenRgb[2] * rem, 0.0)
        val mRemXyz = primariesToXyz(rRem, gRem, bRem, D65_W)
        val mOutset = mul3x3(mul3x3(M_XYZ_TO_SRGB, mRemXyz), mul3x3(invert3x3(mInXyz), M_SRGB_TO_XYZ))

        return SigmoidParams(
            middleGrey = MIDDLE_GREY.toFloat(),
            filmFogA = a.toFloat(),
            filmPowerP = p.toFloat(),
            paperPowerQ = q.toFloat(),
            preserveHue = preserveHue.toFloat(),
            insetColMajor = toColMajorFloat(mInset),
            outsetColMajor = toColMajorFloat(mOutset),
            vignette = vignette,
            grain = grain,
            shadowTintRgb = shadowTintRgb,
            highlightTintRgb = highlightTintRgb
        )
    }

    private fun adjustPrimary(p: DoubleArray, atten: Double, rotDeg: Double): DoubleArray {
        val vx = p[0] - D65_W[0]
        val vy = p[1] - D65_W[1]
        val s = 1.0 - atten
        val rad = Math.toRadians(rotDeg)
        val c = cos(rad); val sn = sin(rad)
        return doubleArrayOf(D65_W[0] + s * (vx * c - vy * sn), D65_W[1] + s * (vx * sn + vy * c))
    }

    private fun primariesToXyz(r: DoubleArray, g: DoubleArray, b: DoubleArray, w: DoubleArray): DoubleArray {
        fun xyToXyz(p: DoubleArray) = doubleArrayOf(p[0] / p[1], 1.0, (1.0 - p[0] - p[1]) / p[1])
        val xr = xyToXyz(r); val xg = xyToXyz(g); val xb = xyToXyz(b); val xw = xyToXyz(w)
        val m = doubleArrayOf(xr[0], xg[0], xb[0], xr[1], xg[1], xb[1], xr[2], xg[2], xb[2])
        val inv = invert3x3(m)
        val s0 = inv[0] * xw[0] + inv[1] * xw[1] + inv[2] * xw[2]
        val s1 = inv[3] * xw[0] + inv[4] * xw[1] + inv[5] * xw[2]
        val s2 = inv[6] * xw[0] + inv[7] * xw[1] + inv[8] * xw[2]
        return doubleArrayOf(
            m[0] * s0, m[1] * s1, m[2] * s2,
            m[3] * s0, m[4] * s1, m[5] * s2,
            m[6] * s0, m[7] * s1, m[8] * s2
        )
    }

    private fun mul3x3(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        val r = (i / 3) * 3; val c = i % 3
        a[r] * b[c] + a[r + 1] * b[c + 3] + a[r + 2] * b[c + 6]
    }

    private fun invert3x3(m: DoubleArray): DoubleArray {
        val c00 = m[4] * m[8] - m[5] * m[7]
        val c01 = -(m[3] * m[8] - m[5] * m[6])
        val c02 = m[3] * m[7] - m[4] * m[6]
        val inv = 1.0 / (m[0] * c00 + m[1] * c01 + m[2] * c02)
        return doubleArrayOf(
            c00 * inv, -(m[1] * m[8] - m[2] * m[7]) * inv, (m[1] * m[5] - m[2] * m[4]) * inv,
            c01 * inv,  (m[0] * m[8] - m[2] * m[6]) * inv, -(m[0] * m[5] - m[2] * m[3]) * inv,
            c02 * inv, -(m[0] * m[7] - m[1] * m[6]) * inv, (m[0] * m[4] - m[1] * m[3]) * inv
        )
    }

    private fun toColMajorFloat(m: DoubleArray) = floatArrayOf(
        m[0].toFloat(), m[3].toFloat(), m[6].toFloat(),
        m[1].toFloat(), m[4].toFloat(), m[7].toFloat(),
        m[2].toFloat(), m[5].toFloat(), m[8].toFloat()
    )
}
