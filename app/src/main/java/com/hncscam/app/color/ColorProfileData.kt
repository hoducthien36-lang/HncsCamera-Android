package com.hncscam.app.color

import android.content.Context
import android.opengl.GLES30
import com.hncscam.app.gl.GlKit
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HsvLookTable(
    val hueDivs: Int,
    val satDivs: Int,
    val valDivs: Int,
    val srgbEncoded: Boolean,
    val rgbaData: FloatArray
) {
    fun uploadToCurrentGlContext(): Int {
        val buf = ByteBuffer.allocateDirect(rgbaData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(rgbaData); position(0) }

        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            satDivs, hueDivs, valDivs, 0,
            GLES30.GL_RGBA, GLES30.GL_FLOAT, buf
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        return texId
    }

    companion object {
        fun loadFromAsset(context: Context, assetPath: String): HsvLookTable =
            context.assets.open(assetPath).use(::parseBinaryHsv3d)

        fun parseBinaryHsv3d(input: InputStream): HsvLookTable {
            val bytes = input.readBytes()
            require(bytes.size >= 20 && String(bytes, 0, 4) == "HSV3") { "无效的 .hsv3d 色彩表" }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(4)
            val hueDivs = bb.int
            val satDivs = bb.int
            val valDivs = bb.int
            val encoding = bb.int
            val count = valDivs * hueDivs * satDivs
            val rgba = FloatArray(count * 4)
            for (i in 0 until count) {
                rgba[i * 4] = bb.float
                rgba[i * 4 + 1] = bb.float
                rgba[i * 4 + 2] = bb.float
                rgba[i * 4 + 3] = 0f
            }
            return HsvLookTable(hueDivs, satDivs, valDivs, encoding != 0, rgba)
        }

        fun fromDngTriplets(hueDivs: Int, satDivs: Int, valDivs: Int, srgbEncoded: Boolean, triplets: FloatArray): HsvLookTable {
            val count = valDivs * hueDivs * satDivs
            val rgba = FloatArray(count * 4)
            for (i in 0 until count) {
                rgba[i * 4] = triplets[i * 3]
                rgba[i * 4 + 1] = triplets[i * 3 + 1]
                rgba[i * 4 + 2] = triplets[i * 3 + 2]
                rgba[i * 4 + 3] = 0f
            }
            return HsvLookTable(hueDivs, satDivs, valDivs, srgbEncoded, rgba)
        }
    }
}

class ToneCurve1D(val samples: FloatArray) {
    fun uploadToCurrentGlContext(): Int {
        val buf = ByteBuffer.allocateDirect(samples.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(samples); position(0) }
        val texId = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16F,
            samples.size, 1, 0, GLES30.GL_RED, GLES30.GL_FLOAT, buf
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return texId
    }

    companion object {
        fun fromKnots(xs: FloatArray, ys: FloatArray, numSamples: Int = 256): ToneCurve1D {
            val n = minOf(xs.size, ys.size)
            if (n < 2) return ToneCurve1D(FloatArray(numSamples) { it / (numSamples - 1f) })

            val dx = FloatArray(n - 1) { i -> (xs[i + 1] - xs[i]).coerceAtLeast(1e-6f) }
            val slope = FloatArray(n - 1) { i -> (ys[i + 1] - ys[i]) / dx[i] }
            val m = FloatArray(n)
            m[0] = slope[0]
            m[n - 1] = slope[n - 2]
            for (i in 1 until n - 1) {
                m[i] = if (slope[i - 1] * slope[i] <= 0f) 0f else {
                    val w1 = 2f * dx[i] + dx[i - 1]
                    val w2 = dx[i] + 2f * dx[i - 1]
                    (w1 + w2) / (w1 / slope[i - 1] + w2 / slope[i])
                }
            }

            val out = FloatArray(numSamples)
            var seg = 0
            for (k in 0 until numSamples) {
                val x = k / (numSamples - 1f)
                while (seg < n - 2 && x > xs[seg + 1]) seg++
                val h = dx[seg]
                val t = ((x - xs[seg]) / h).coerceIn(0f, 1f)
                val t2 = t * t; val t3 = t2 * t
                out[k] = ((2f * t3 - 3f * t2 + 1f) * ys[seg] +
                    (t3 - 2f * t2 + t) * h * m[seg] +
                    (-2f * t3 + 3f * t2) * ys[seg + 1] +
                    (t3 - t2) * h * m[seg + 1]).coerceIn(0f, 1f)
            }
            return ToneCurve1D(out)
        }
    }
}

class Rgb3dLut(val name: String, val size: Int, val rgbaData: FloatArray) {
    fun uploadToCurrentGlContext(): Int {
        val buf = ByteBuffer.allocateDirect(rgbaData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(rgbaData); position(0) }
        val texId = GlKit.createTexture(GLES30.GL_TEXTURE_3D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            size, size, size, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, buf
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        return texId
    }
}

data class ActiveColorProfile(
    val label: String,
    val sigmoid: SigmoidParams,
    val hsvLookTable: HsvLookTable,
    val dcpToneCurve: ToneCurve1D? = null,
    val dcpExposureOffsetEv: Float = 0f,
    val externalRgbLut: Rgb3dLut? = null,
    val isExternalDcp: Boolean = false
)
