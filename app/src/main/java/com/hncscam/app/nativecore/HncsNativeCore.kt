package com.hncscam.app.nativecore

import java.nio.ByteBuffer

/**
 * Zero-copy JNI bridge to `libhncs_core.so` (Rust ARM64 NEON native engine).
 */
object HncsNativeCore {

    val isLoaded: Boolean = runCatching {
        System.loadLibrary("hncs_core")
        nativeEngineVersion() >= 1120
    }.getOrDefault(false)

    @JvmStatic external fun nativeEngineVersion(): Int

    @JvmStatic external fun nativeSolveSigmoid(
        contrast: Double,
        skew: Double,
        attenR: Double, attenG: Double, attenB: Double,
        rotR: Double, rotG: Double, rotB: Double,
        purityRecovery: Double
    ): FloatArray?

    @JvmStatic external fun nativeEvalPchip(xs: FloatArray, ys: FloatArray, numSamples: Int): FloatArray?

    @JvmStatic external fun nativeAlignRawFrame(
        refBayer: ByteBuffer,
        altBayer: ByteBuffer,
        width: Int,
        height: Int,
        outMotionRgba: ByteBuffer
    ): Boolean

    @JvmStatic external fun nativeComputeGuidedHdr(
        meterRgba: ByteBuffer,
        width: Int,
        height: Int,
        userEv: Float,
        noiseS: Float,
        noiseO: Float,
        frameCount: Int,
        outGainRgba: ByteBuffer
    ): FloatArray?

    @JvmStatic external fun nativeEstimateDepth3d(
        argbPixels: IntArray,
        width: Int,
        height: Int,
        maskRgba: ByteBuffer?,
        maskW: Int,
        maskH: Int,
        hasPortrait: Boolean,
        focusX: Float,
        focusY: Float,
        outDepthRgba: ByteBuffer,
        outDepthFloats: FloatArray
    ): Float

    @JvmStatic external fun nativeCloneReferenceStyle(
        argbPixels: IntArray,
        outHsvRgba: FloatArray,
        outCurve256: FloatArray
    ): Boolean

    @JvmStatic external fun nativeParseCubeLut(bytes: ByteArray): FloatArray?

    @JvmStatic external fun nativeEstimateRadialCaRgba(
        rgbaBuf: ByteBuffer,
        width: Int,
        height: Int
    ): FloatArray?

    @JvmStatic external fun nativeEstimateRadialCaArgb(
        argbPixels: IntArray,
        width: Int,
        height: Int
    ): FloatArray?

    @JvmStatic external fun nativeMergeBracketedDct(
        frameBufs: Array<ByteBuffer>,
        motionBufs: Array<ByteBuffer>,
        exposureRatios: FloatArray,
        width: Int,
        height: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        noiseS: Float,
        noiseO: Float,
        outHdrFloatBuf: ByteBuffer
    ): Boolean

    @JvmStatic external fun nativeMfsrBayerSplat(
        frameBufs: Array<ByteBuffer>,
        exposureRatios: FloatArray,
        rawW: Int,
        rawH: Int,
        cfaPattern: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        wbGains: FloatArray,
        noiseS: Float,
        noiseO: Float,
        zoom: Float,
        outW: Int,
        outH: Int,
        outRgbaFloatBuf: ByteBuffer
    ): Boolean

    @JvmStatic external fun nativeParseDcpProfile(
        bytes: ByteArray,
        outMetaInt: IntArray,
        outMetaFloat: FloatArray
    ): FloatArray?
}
