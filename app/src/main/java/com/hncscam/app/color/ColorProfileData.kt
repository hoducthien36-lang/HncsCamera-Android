package com.hncscam.app.color

import android.content.Context
import android.opengl.GLES30
import com.hncscam.app.gl.GlKit
import com.hncscam.app.nativecore.HncsNativeCore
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
            val hueDivs = bb.int; val satDivs = bb.int; val valDivs = bb.int; val encoding = bb.int
            val count = valDivs * hueDivs * satDivs
            val rgba = FloatArray(count * 4)
            for (i in 0 until count) {
                rgba[i * 4] = bb.float; rgba[i * 4 + 1] = bb.float; rgba[i * 4 + 2] = bb.float; rgba[i * 4 + 3] = 0f
            }
            return HsvLookTable(hueDivs, satDivs, valDivs, encoding != 0, rgba)
        }

        fun fromDngTriplets(hueDivs: Int, satDivs: Int, valDivs: Int, srgbEncoded: Boolean, triplets: FloatArray): HsvLookTable {
            val count = valDivs * hueDivs * satDivs
            val rgba = FloatArray(count * 4)
            for (i in 0 until count) {
                rgba[i * 4] = triplets[i * 3]; rgba[i * 4 + 1] = triplets[i * 3 + 1]; rgba[i * 4 + 2] = triplets[i * 3 + 2]; rgba[i * 4 + 3] = 0f
            }
            return HsvLookTable(hueDivs, satDivs, valDivs, srgbEncoded, rgba)
        }
    }
}

class ToneCurve1D(val samples: FloatArray) {
    fun uploadToCurrentGlContext(): Int {
        val buf = ByteBuffer.allocateDirect(samples.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(samples); position(0) }
        val texId = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16F, samples.size, 1, 0, GLES30.GL_RED, GLES30.GL_FLOAT, buf)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return texId
    }

    companion object {
        fun fromKnots(xs: FloatArray, ys: FloatArray, numSamples: Int = 256): ToneCurve1D {
            val samples = if (HncsNativeCore.isLoaded) {
                HncsNativeCore.nativeEvalPchip(xs, ys, numSamples)
            } else null
            return ToneCurve1D(samples ?: FloatArray(numSamples) { it / (numSamples - 1f).coerceAtLeast(1f) })
        }
    }
}

class Rgb3dLut(val name: String, val size: Int, val rgbaData: FloatArray) {
    fun uploadToCurrentGlContext(): Int {
        val buf = ByteBuffer.allocateDirect(rgbaData.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(rgbaData); position(0) }
        val texId = GlKit.createTexture(GLES30.GL_TEXTURE_3D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F, size, size, size, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, buf)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        return texId
    }
}

data class ActiveColorProfile(
    val label: String,
    val sigmoid: SigmoidParams,
    val hsvLookDay: HsvLookTable,          // 6504K Outdoor Daylight 3D ProPhoto-HSV Table
    val hsvLookTung: HsvLookTable,         // 2856K Indoor Tungsten 3D ProPhoto-HSV Table
    val useHasselbladRgbSpace: Boolean,    // Renders film curve inside measured Hasselblad RGB (Phocus 4.2.1)!
    val dcpToneCurve: ToneCurve1D? = null,
    val dcpExposureOffsetEv: Float = 0f,
    val externalRgbLut: Rgb3dLut? = null,
    val isExternalDcp: Boolean = false
)
