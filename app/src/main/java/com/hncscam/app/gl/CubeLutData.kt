package com.hncscam.app.gl

import android.opengl.GLES30
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class CubeLutData(
    val name: String,
    val size: Int,
    val rgbData: FloatArray
) {
    fun uploadToCurrentGlContext(): Int {
        val buffer = ByteBuffer.allocateDirect(rgbData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(rgbData)
                position(0)
            }

        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        val texId = texIds[0]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB16F,
            size,
            size,
            size,
            0,
            GLES30.GL_RGB,
            GLES30.GL_FLOAT,
            buffer
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        return texId
    }

    companion object {
        fun parse(name: String, inputStream: InputStream): CubeLutData {
            var lutSize = 0
            val floats = ArrayList<Float>(33 * 33 * 33 * 3)

            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                reader.forEachLine { rawLine ->
                    val line = rawLine.trim()
                    if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                    if (line.startsWith("LUT_3D_SIZE")) {
                        val tokens = line.split(Regex("""\s+"""))
                        if (tokens.size >= 2) {
                            lutSize = tokens[1].toInt()
                        }
                        return@forEachLine
                    }
                    if (line.startsWith("TITLE") || line.startsWith("DOMAIN_")) {
                        return@forEachLine
                    }
                    val first = line[0]
                    if (first.isDigit() || first == '-' || first == '.') {
                        val parts = line.split(Regex("""\s+"""))
                        if (parts.size >= 3) {
                            floats.add(parts[0].toFloat().coerceIn(0f, 1f))
                            floats.add(parts[1].toFloat().coerceIn(0f, 1f))
                            floats.add(parts[2].toFloat().coerceIn(0f, 1f))
                        }
                    }
                }
            }

            val expected = lutSize * lutSize * lutSize * 3
            require(lutSize in 2..65 && floats.size == expected) {
                "无效的 .cube 3D LUT 文件 (size=$lutSize, 数据点=${floats.size / 3})"
            }
            return CubeLutData(name, lutSize, floats.toFloatArray())
        }
    }
}
