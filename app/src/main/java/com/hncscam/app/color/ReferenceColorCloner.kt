package com.hncscam.app.color

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.hncscam.app.nativecore.HncsNativeCore
import java.io.InputStream

/**
 * One-Tap Master Style Cloning ("一键偷色") powered by Rust `hncs-core::color_cloner`
 * (Pitié & Kokaram 2007 Monge-Kantorovich Optimal Transport in OKLab + PCHIP ToneCurve).
 */
object ReferenceColorCloner {

    private const val H_DIVS = 36
    private const val S_DIVS = 12
    private const val V_DIVS = 8

    fun cloneFromStream(name: String, inputStream: InputStream): ImportedColorAsset.DcpProfile {
        require(HncsNativeCore.isLoaded) { "Rust 原生色彩引擎未加载" }
        val bytes = inputStream.use { it.readBytes() }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法识别所选参考图片" }

        val sampleSize = (maxOf(bounds.outWidth, bounds.outHeight) / 256).coerceAtLeast(1)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleSize })
            ?: error("解码参考图失败")

        try {
            val scaled = Bitmap.createScaledBitmap(bmp, 160, 160, true)
            val pixels = IntArray(160 * 160)
            scaled.getPixels(pixels, 0, 160, 0, 0, 160, 160)
            if (scaled !== bmp) scaled.recycle()

            val hsvRgba = FloatArray(V_DIVS * H_DIVS * S_DIVS * 4)
            val curve256 = FloatArray(256)
            val ok = HncsNativeCore.nativeCloneReferenceStyle(pixels, hsvRgba, curve256)
            require(ok) { "最优传输求解失败" }

            return ImportedColorAsset.DcpProfile(
                name = "偷色·${name.take(12)}",
                lookTable = HsvLookTable(H_DIVS, S_DIVS, V_DIVS, true, hsvRgba),
                toneCurve = ToneCurve1D(curve256),
                baselineExposureEv = 0f
            )
        } finally {
            bmp.recycle()
        }
    }
}
