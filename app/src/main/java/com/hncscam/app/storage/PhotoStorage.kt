package com.hncscam.app.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PhotoStorage {

    private val timeFmt = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    fun saveJpegToGallery(context: Context, bitmap: Bitmap, rotationDeg: Int, styleTag: String): String {
        val fileName = "HNCS_${styleTag}_${timeFmt.format(Date())}.jpg"
        val tmp = File(context.cacheDir, fileName)
        try {
            FileOutputStream(tmp).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 96, it) }
            runCatching {
                ExifInterface(tmp.absolutePath).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(rotationDeg).toString())
                    setAttribute(ExifInterface.TAG_SOFTWARE, "HNCS Film Camera ($styleTag)")
                    saveAttributes()
                }
            }
            writeToMediaStore(context, fileName, "image/jpeg") { out ->
                tmp.inputStream().use { it.copyTo(out) }
            }
        } finally {
            tmp.delete()
        }
        return fileName
    }

    fun saveDngToGallery(
        context: Context,
        chars: CameraCharacteristics,
        result: TotalCaptureResult,
        rawImage: Image,
        rotationDeg: Int
    ) {
        val fileName = "HNCS_RAW_${timeFmt.format(Date())}.dng"
        writeToMediaStore(context, fileName, "image/x-adobe-dng") { out ->
            DngCreator(chars, result).use { creator ->
                creator.setOrientation(exifOrientation(rotationDeg))
                creator.writeImage(out, rawImage)
            }
        }
    }

    private fun writeToMediaStore(context: Context, name: String, mime: String, writer: (OutputStream) -> Unit) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/HncsCamera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("无法写入系统相册")
        resolver.openOutputStream(uri)?.use(writer)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }

    private fun exifOrientation(deg: Int): Int = when ((deg % 360 + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }
}
