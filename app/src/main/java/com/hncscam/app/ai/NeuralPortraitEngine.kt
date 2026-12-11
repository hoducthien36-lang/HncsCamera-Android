package com.hncscam.app.ai

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

class PortraitMaskData(
    val width: Int,
    val height: Int,
    val rgbaBytes: ByteBuffer,
    val hasSubject: Boolean
)

class NeuralPortraitEngine {

    private var segmenter: Segmenter? = null

    private fun getOrInit(): Segmenter? = runCatching {
        segmenter ?: Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .enableRawSizeMask()
                .build()
        ).also { segmenter = it }
    }.getOrNull()

    fun segmentPortrait(uprightPhoto: Bitmap): PortraitMaskData? {
        val client = getOrInit() ?: return null
        val maxDim = 384
        val scale = (maxDim.toFloat() / maxOf(uprightPhoto.width, uprightPhoto.height)).coerceAtMost(1f)
        val sw = (uprightPhoto.width * scale).toInt().coerceAtLeast(64)
        val sh = (uprightPhoto.height * scale).toInt().coerceAtLeast(64)
        val scaled = Bitmap.createScaledBitmap(uprightPhoto, sw, sh, true)

        return try {
            val mask = Tasks.await(client.process(InputImage.fromBitmap(scaled, 0)), 1800L, TimeUnit.MILLISECONDS)
            val mw = mask.width
            val mh = mask.height
            val floatBuf = mask.buffer
            floatBuf.rewind()

            val count = mw * mh
            val rgba = ByteBuffer.allocateDirect(count * 4)
            var sumConf = 0f
            var peakConf = 0f
            for (i in 0 until count) {
                val c = floatBuf.float.coerceIn(0f, 1f)
                sumConf += c
                if (c > peakConf) peakConf = c
                val b = (c * 255f).toInt().toByte()
                rgba.put(b); rgba.put(b); rgba.put(b); rgba.put(-1)
            }
            rgba.rewind()

            val meanConf = sumConf / count.coerceAtLeast(1)
            val hasSubject = meanConf in 0.03f..0.88f && peakConf >= 0.68f
            PortraitMaskData(mw, mh, rgba, hasSubject)
        } catch (_: Exception) {
            null
        } finally {
            if (scaled !== uprightPhoto) scaled.recycle()
        }
    }

    fun release() {
        runCatching { segmenter?.close() }
        segmenter = null
    }
}
