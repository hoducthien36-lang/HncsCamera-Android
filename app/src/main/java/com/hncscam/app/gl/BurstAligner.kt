package com.hncscam.app.gl

import android.opengl.GLES30
import com.hncscam.app.camera.RawFrameSnapshot
import com.hncscam.app.nativecore.HncsNativeCore
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Delegates zero-copy 16-bit Bayer tile alignment directly to Rust (`hncs-core::burst_align`).
 */
object BurstAligner {

    private const val TILE_X = 8
    private const val TILE_Y = 6

    fun buildMotionTexture(ref: RawFrameSnapshot, alt: RawFrameSnapshot): Int {
        val motionBytes = ByteBuffer.allocateDirect(TILE_X * TILE_Y * 4).order(ByteOrder.nativeOrder())
        val ok = HncsNativeCore.isLoaded && HncsNativeCore.nativeAlignRawFrame(
            ref.bayerBuffer, alt.bayerBuffer, ref.width, ref.height, motionBytes
        )
        if (!ok) {
            // Identity zero-shift fallback (127 = 0.0 quads)
            for (i in 0 until TILE_X * TILE_Y) {
                motionBytes.put(127.toByte()); motionBytes.put(127.toByte()); motionBytes.put(0); motionBytes.put(-1)
            }
        }
        motionBytes.rewind()

        val tex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, TILE_X, TILE_Y, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, motionBytes)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return tex
    }
}
