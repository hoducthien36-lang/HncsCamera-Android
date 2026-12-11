package com.hncscam.app.color

import android.graphics.BitmapFactory
import com.hncscam.app.nativecore.HncsNativeCore
import java.io.InputStream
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

/**
 * Delegates `.dcp` binary TIFF/IFD & `.cube` 3D LUT parsing to memory-safe Rust `hncs-core::dcp_parser`,
 * and decodes RawTherapee HaldCLUT `.png` images natively.
 */
object ExternalProfileLoader {

    fun loadAuto(fallbackName: String, inputStream: InputStream): ImportedColorAsset {
        val bytes = inputStream.use { it.readBytes() }
        require(bytes.size >= 8) { "文件内容为空或过短" }

        // 1. PNG magic -> RawTherapee HaldCLUT
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            return ImportedColorAsset.Lut3D(parseHaldClutPng(fallbackName, bytes))
        }

        require(HncsNativeCore.isLoaded) { "Rust 原生解析引擎未加载" }

        // 2. TIFF/DCP magic -> Pure Rust Adobe DCP parser
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if ((b0 == 0x49 && b1 == 0x49) || (b0 == 0x4D && b1 == 0x4D)) {
            val metaI = IntArray(5)
            val metaF = FloatArray(1)
            val packed = HncsNativeCore.nativeParseDcpProfile(bytes, metaI, metaF)
            if (packed != null) {
                val (hd, sd, vd, srgbEnc, hasCurve) = listOf(metaI[0], metaI[1], metaI[2], metaI[3], metaI[4])
                val hsvLen = hd * sd * vd * 4
                val hsvRgba = packed.copyOfRange(0, hsvLen)
                val curve = if (hasCurve != 0 && packed.size >= hsvLen + 256) {
                    ToneCurve1D(packed.copyOfRange(hsvLen, hsvLen + 256))
                } else null
                return ImportedColorAsset.DcpProfile(
                    name = fallbackName.take(28),
                    lookTable = HsvLookTable(hd, sd, vd, srgbEnc != 0, hsvRgba),
                    toneCurve = curve,
                    baselineExposureEv = metaF[0]
                )
            }
        }

        // 3. Pure Rust .cube 3D LUT parser
        val cubePacked = HncsNativeCore.nativeParseCubeLut(bytes)
            ?: error("不支持的文件格式（仅支持 .dcp、.cube 或 HaldCLUT .png）")
        val lutSize = cubePacked[0].toInt()
        val rgba = cubePacked.copyOfRange(1, cubePacked.size)
        return ImportedColorAsset.Lut3D(Rgb3dLut("$fallbackName (${lutSize}³)", lutSize, rgba))
    }

    private fun parseHaldClutPng(name: String, bytes: ByteArray): Rgb3dLut {
        val opts = BitmapFactory.Options().apply { inScaled = false; inPremultiplied = false }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: error("无法解码 HaldCLUT PNG")
        try {
            require(bmp.width == bmp.height && bmp.width >= 64) { "PNG 尺寸不是标准的正方形 HaldCLUT" }
            val total = bmp.width * bmp.height
            val cubeSize = cbrt(total.toDouble()).roundToInt()
            require(cubeSize * cubeSize * cubeSize == total && cubeSize in 8..65) {
                "无效的 HaldCLUT 尺寸 (${bmp.width}×${bmp.height})"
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
}
