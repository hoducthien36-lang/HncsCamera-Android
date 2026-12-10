package com.hncscam.app.color

import android.graphics.BitmapFactory
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cbrt
import kotlin.math.roundToInt

sealed class ImportedColorAsset {
    data class DcpProfile(
        val name: String,
        val lookTable: HsvLookTable,
        val toneCurve: ToneCurve1D?,
        val baselineExposureEv: Float
    ) : ImportedColorAsset()

    data class Lut3D(val lut: Rgb3dLut) : ImportedColorAsset()
}

object ExternalProfileLoader {

    fun loadAuto(fallbackName: String, inputStream: InputStream): ImportedColorAsset {
        val bytes = inputStream.readBytes()
        require(bytes.size >= 8) { "文件内容为空或过短" }

        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            return ImportedColorAsset.Lut3D(parseHaldClutPng(fallbackName, bytes))
        }

        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if ((b0 == 0x49 && b1 == 0x49) || (b0 == 0x4D && b1 == 0x4D)) {
            val order = if (b0 == 0x49) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            val magic = ByteBuffer.wrap(bytes, 2, 2).order(order).short.toInt() and 0xFFFF
            if (magic == 0x4352 || magic == 0x002A) {
                return parseDcp(fallbackName, bytes, order)
            }
        }

        return ImportedColorAsset.Lut3D(parseCube(fallbackName, bytes))
    }

    private fun parseDcp(fallbackName: String, bytes: ByteArray, order: ByteOrder): ImportedColorAsset.DcpProfile {
        val bb = ByteBuffer.wrap(bytes).order(order)
        val ifdOffset = bb.getInt(4)
        require(ifdOffset in 8 until bytes.size - 2) { "无效的 DCP 文件结构" }
        val entryCount = bb.getShort(ifdOffset).toInt() and 0xFFFF

        var profileName = fallbackName
        var hsmDims: IntArray? = null
        var hsmData1: FloatArray? = null
        var hsmData2: FloatArray? = null
        var hsmEncoding = 0
        var lookDims: IntArray? = null
        var lookData: FloatArray? = null
        var lookEncoding = 0
        var toneCurvePairs: FloatArray? = null
        var baselineExp = 0f

        for (i in 0 until entryCount) {
            val off = ifdOffset + 2 + i * 12
            if (off + 12 > bytes.size) break
            val tag = bb.getShort(off).toInt() and 0xFFFF
            val type = bb.getShort(off + 2).toInt() and 0xFFFF
            val count = bb.getInt(off + 4)
            val valOffField = off + 8

            when (tag) {
                50936 -> readAscii(bytes, bb, count, valOffField)?.takeIf { it.isNotBlank() }?.let { profileName = it }
                50937 -> hsmDims = readInts(bytes, bb, type, count, valOffField)
                50938 -> hsmData1 = readFloats(bytes, bb, type, count, valOffField)
                50939 -> hsmData2 = readFloats(bytes, bb, type, count, valOffField)
                51107 -> hsmEncoding = readInts(bytes, bb, type, count, valOffField)?.firstOrNull() ?: 0
                50981 -> lookDims = readInts(bytes, bb, type, count, valOffField)
                50982 -> lookData = readFloats(bytes, bb, type, count, valOffField)
                51108 -> lookEncoding = readInts(bytes, bb, type, count, valOffField)?.firstOrNull() ?: 0
                50940 -> toneCurvePairs = readFloats(bytes, bb, type, count, valOffField)
                51109 -> baselineExp = readFloats(bytes, bb, type, count, valOffField)?.firstOrNull() ?: 0f
            }
        }

        val table = when {
            lookDims != null && lookDims.size >= 3 && lookData != null &&
                lookData.size >= lookDims[0] * lookDims[1] * lookDims[2] * 3 ->
                HsvLookTable.fromDngTriplets(lookDims[0], lookDims[1], lookDims[2], lookEncoding != 0, lookData)

            hsmDims != null && hsmDims.size >= 3 && (hsmData2 != null || hsmData1 != null) -> {
                val src = hsmData2 ?: hsmData1!!
                require(src.size >= hsmDims[0] * hsmDims[1] * hsmDims[2] * 3) { "DCP HueSatMap 数据长度不匹配" }
                HsvLookTable.fromDngTriplets(hsmDims[0], hsmDims[1], hsmDims[2], hsmEncoding != 0, src)
            }

            else -> HsvLookTable(1, 1, 1, true, floatArrayOf(0f, 1f, 1f, 0f))
        }

        val curve = toneCurvePairs?.takeIf { it.size >= 4 && it.size % 2 == 0 }?.let { pairs ->
            val n = pairs.size / 2
            ToneCurve1D.fromKnots(FloatArray(n) { pairs[it * 2] }, FloatArray(n) { pairs[it * 2 + 1] })
        }

        return ImportedColorAsset.DcpProfile(
            name = profileName.take(28),
            lookTable = table,
            toneCurve = curve,
            baselineExposureEv = baselineExp.coerceIn(-2f, 2f)
        )
    }

    private fun parseHaldClutPng(name: String, bytes: ByteArray): Rgb3dLut {
        val opts = BitmapFactory.Options().apply { inScaled = false; inPremultiplied = false }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: error("无法解码 HaldCLUT PNG")
        try {
            require(bmp.width == bmp.height && bmp.width >= 64) { "PNG 尺寸不是标准的正方形 HaldCLUT" }
            val total = bmp.width * bmp.height
            val cubeSize = cbrt(total.toDouble()).roundToInt()
            require(cubeSize * cubeSize * cubeSize == total && cubeSize in 8..65) {
                "无效的 HaldCLUT 尺寸 (${bmp.width}×${bmp.height})，请使用标准 HaldCLUT PNG（如 512×512）"
            }
            val pixels = IntArray(total)
            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)

            val outSize = if (cubeSize > 48) 33 else cubeSize
            val rgba = FloatArray(outSize * outSize * outSize * 4)
            var dst = 0
            for (b in 0 until outSize) {
                val sb = (b * (cubeSize - 1) + (outSize - 1) / 2) / (outSize - 1)
                for (g in 0 until outSize) {
                    val sg = (g * (cubeSize - 1) + (outSize - 1) / 2) / (outSize - 1)
                    for (r in 0 until outSize) {
                        val sr = (r * (cubeSize - 1) + (outSize - 1) / 2) / (outSize - 1)
                        val px = pixels[(sb * cubeSize + sg) * cubeSize + sr]
                        rgba[dst++] = ((px shr 16) and 0xFF) / 255f
                        rgba[dst++] = ((px shr 8) and 0xFF) / 255f
                        rgba[dst++] = (px and 0xFF) / 255f
                        rgba[dst++] = 1f
                    }
                }
            }
            return Rgb3dLut("$name (Hald ${outSize}³)", outSize, rgba)
        } finally {
            bmp.recycle()
        }
    }

    private fun parseCube(name: String, bytes: ByteArray): Rgb3dLut {
        var lutSize = 0
        val rgba = ArrayList<Float>(33 * 33 * 33 * 4)
        BufferedReader(InputStreamReader(ByteArrayInputStream(bytes))).use { reader ->
            reader.forEachLine { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                if (line.startsWith("LUT_3D_SIZE")) {
                    lutSize = line.split(Regex("""\s+""")).getOrNull(1)?.toIntOrNull() ?: 0
                    return@forEachLine
                }
                val ch = line[0]
                if (ch.isDigit() || ch == '-' || ch == '.') {
                    val p = line.split(Regex("""\s+"""))
                    if (p.size >= 3) {
                        rgba.add(p[0].toFloat().coerceIn(0f, 1f))
                        rgba.add(p[1].toFloat().coerceIn(0f, 1f))
                        rgba.add(p[2].toFloat().coerceIn(0f, 1f))
                        rgba.add(1f)
                    }
                }
            }
        }
        val expected = lutSize * lutSize * lutSize * 4
        require(lutSize in 2..65 && rgba.size == expected) {
            "不支持的文件格式（仅支持 .dcp、.cube 或 HaldCLUT .png）"
        }
        return Rgb3dLut("$name (${lutSize}³)", lutSize, rgba.toFloatArray())
    }

    private fun typeBytes(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 1
    }

    private fun dataOffset(bb: ByteBuffer, type: Int, count: Int, valOffField: Int): Int =
        if (count * typeBytes(type) <= 4) valOffField else bb.getInt(valOffField)

    private fun readAscii(bytes: ByteArray, bb: ByteBuffer, count: Int, valOffField: Int): String? {
        if (count <= 0) return null
        val pos = dataOffset(bb, 2, count, valOffField)
        if (pos < 0 || pos + count > bytes.size) return null
        return String(bytes, pos, count, Charsets.UTF_8).trimEnd('\u0000').trim()
    }

    private fun readInts(bytes: ByteArray, bb: ByteBuffer, type: Int, count: Int, valOffField: Int): IntArray? {
        val tb = typeBytes(type)
        val pos = dataOffset(bb, type, count, valOffField)
        if (count <= 0 || pos < 0 || pos + count * tb > bytes.size) return null
        return IntArray(count) { i ->
            when (type) {
                3 -> bb.getShort(pos + i * 2).toInt() and 0xFFFF
                4, 9 -> bb.getInt(pos + i * 4)
                else -> bytes[pos + i].toInt() and 0xFF
            }
        }
    }

    private fun readFloats(bytes: ByteArray, bb: ByteBuffer, type: Int, count: Int, valOffField: Int): FloatArray? {
        val tb = typeBytes(type)
        val pos = dataOffset(bb, type, count, valOffField)
        if (count <= 0 || pos < 0 || pos + count * tb > bytes.size) return null
        return FloatArray(count) { i ->
            when (type) {
                11 -> bb.getFloat(pos + i * 4)
                12 -> bb.getDouble(pos + i * 8).toFloat()
                5 -> {
                    val num = bb.getInt(pos + i * 8).toLong() and 0xFFFFFFFFL
                    val den = bb.getInt(pos + i * 8 + 4).toLong() and 0xFFFFFFFFL
                    if (den != 0L) num.toFloat() / den.toFloat() else 0f
                }
                10 -> {
                    val num = bb.getInt(pos + i * 8)
                    val den = bb.getInt(pos + i * 8 + 4)
                    if (den != 0) num.toFloat() / den.toFloat() else 0f
                }
                else -> 0f
            }
        }
    }
}
