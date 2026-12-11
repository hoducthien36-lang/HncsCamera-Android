package com.hncscam.app.color

import com.hncscam.app.nativecore.HncsNativeCore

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
    val highlightTintRgb: FloatArray,
    val vibrance: Float = 0.30f,
    val saturation: Float = 1.08f,
    val exposureGainMul: Float = 1.0f
)

object DarktableSigmoid {

    private val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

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
        highlightTintRgb: FloatArray = floatArrayOf(0f, 0f, 0f),
        vibrance: Float = 0.30f,
        saturation: Float = 1.08f,
        exposureGainMul: Float = 1.0f
    ): SigmoidParams {
        val packed = if (HncsNativeCore.isLoaded) {
            HncsNativeCore.nativeSolveSigmoid(
                contrast, skew,
                attenRgb[0], attenRgb[1], attenRgb[2],
                rotDegRgb[0], rotDegRgb[1], rotDegRgb[2],
                purityRecovery
            )
        } else null

        return if (packed != null && packed.size == 22) {
            SigmoidParams(
                middleGrey = packed[0],
                filmFogA = packed[1],
                filmPowerP = packed[2],
                paperPowerQ = packed[3],
                preserveHue = preserveHue.toFloat(),
                insetColMajor = packed.copyOfRange(4, 13),
                outsetColMajor = packed.copyOfRange(13, 22),
                vignette = vignette,
                grain = grain,
                shadowTintRgb = shadowTintRgb,
                highlightTintRgb = highlightTintRgb,
                vibrance = vibrance,
                saturation = saturation,
                exposureGainMul = exposureGainMul
            )
        } else {
            SigmoidParams(
                0.1845f, 4.42f, 1.72f, 1.0f, preserveHue.toFloat(), IDENTITY, IDENTITY,
                vignette, grain, shadowTintRgb, highlightTintRgb, vibrance, saturation, exposureGainMul
            )
        }
    }
}
