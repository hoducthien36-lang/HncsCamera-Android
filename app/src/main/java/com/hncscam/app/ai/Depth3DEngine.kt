package com.hncscam.app.ai

import android.graphics.Bitmap
import com.hncscam.app.nativecore.HncsNativeCore
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class OpticalBokehMode(val id: Int, val label: String) {
    OFF(0, "光学虚化:关"),
    HASSELBLAD_SMOOTH(1, "虚化:哈苏柔焦"),
    LEICA_SWIRLY(2, "虚化:徕卡旋焦"),
    ANAMORPHIC_OVAL(3, "虚化:电影椭圆");

    fun next(): OpticalBokehMode = entries[(ordinal + 1) % entries.size]
}

class DepthMap3D(
    val width: Int,
    val height: Int,
    val depthFloats: FloatArray,
    val rgbaBytes: ByteBuffer,
    val focusDepth: Float,
    val hasNeuralSubject: Boolean
) {
    fun sampleDepthAt(normX: Float, normY: Float): Float {
        val x = (normX * (width - 1)).toInt().coerceIn(0, width - 1)
        val y = (normY * (height - 1)).toInt().coerceIn(0, height - 1)
        return depthFloats[y * width + x]
    }
}

object RefocusSessionCache {
    @Volatile var latestPhoto: Bitmap? = null
    @Volatile var latestDepth: DepthMap3D? = null
    @Volatile var latestStyleTag: String = "HNCS"
    @Volatile var latestBokehMode: OpticalBokehMode = OpticalBokehMode.HASSELBLAD_SMOOTH

    @Synchronized
    fun store(photo: Bitmap, depth: DepthMap3D, styleTag: String, bokehMode: OpticalBokehMode) {
        val prev = latestPhoto
        val scale = (2560f / maxOf(photo.width, photo.height)).coerceAtMost(1f)
        latestPhoto = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                photo,
                (photo.width * scale).toInt().coerceAtLeast(128),
                (photo.height * scale).toInt().coerceAtLeast(128),
                true
            )
        } else {
            photo.copy(Bitmap.Config.ARGB_8888, false)
        }
        latestDepth = depth
        latestStyleTag = styleTag
        latestBokehMode = if (bokehMode == OpticalBokehMode.OFF) OpticalBokehMode.HASSELBLAD_SMOOTH else bokehMode
        if (prev != null && !prev.isRecycled) prev.recycle()
    }
}

/**
 * Delegates continuous 3D depth estimation (geodesic chamfer + Laplacian + guided filter)
 * to Rust `hncs-core::depth3d` (~1.5 ms on Snapdragon 8 Elite Gen 5).
 */
object Depth3DEngine {

    private const val DEPTH_LONG = 160

    fun estimateDepth(
        uprightPhoto: Bitmap,
        portraitEngine: NeuralPortraitEngine,
        focusNormX: Float,
        focusNormY: Float
    ): DepthMap3D {
        val scale = (DEPTH_LONG.toFloat() / maxOf(uprightPhoto.width, uprightPhoto.height)).coerceAtMost(1f)
        val w = (uprightPhoto.width * scale).toInt().coerceAtLeast(48)
        val h = (uprightPhoto.height * scale).toInt().coerceAtLeast(48)
        val small = Bitmap.createScaledBitmap(uprightPhoto, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== uprightPhoto) small.recycle()

        val mask = portraitEngine.segmentPortrait(uprightPhoto)
        val hasPortrait = (mask != null && mask.hasSubject)

        val rgba = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val floats = FloatArray(w * h) { 0.35f }
        val focusDepth = if (HncsNativeCore.isLoaded) {
            HncsNativeCore.nativeEstimateDepth3d(
                pixels, w, h,
                mask?.rgbaBytes, mask?.width ?: 0, mask?.height ?: 0, hasPortrait,
                focusNormX, focusNormY,
                rgba, floats
            )
        } else {
            for (i in 0 until w * h) { rgba.put(90); rgba.put(90); rgba.put(90); rgba.put(-1) }
            0.35f
        }
        rgba.rewind()
        return DepthMap3D(w, h, floats, rgba, focusDepth, hasPortrait)
    }
}
