package com.hncscam.app.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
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

    private fun nowTag(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    // Raw string: the regex engine (not the Kotlin compiler) must see \- and \u4e00.
    private fun safeTag(raw: String): String =
        raw.replace(Regex("""[^A-Za-z0-9_\-\u4e00-\u9fa5]"""), "_").take(24).ifEmpty { "HNCS" }

    fun saveJpegToGallery(
        context: Context,
        bitmap: Bitmap,
        rotationDeg: Int,
        styleTag: String,
        preserveUltraHdr: Boolean = false
    ): Uri {
        val cleanTag = safeTag(styleTag)
        val fileName = "HNCS_${cleanTag}_${nowTag()}.jpg"
        val tmp = File(context.cacheDir, fileName)
        try {
            // On Android 14+, Bitmap.compress(JPEG) natively writes ISO 21496-1 Ultra HDR MPF + GainMap!
            FileOutputStream(tmp).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 96, it) }
            // CRITICAL: Skip ExifInterface rewrite on Ultra HDR JPEGs so MPF GainMap tail stays 100% intact!
            if (!preserveUltraHdr) {
                runCatching {
                    ExifInterface(tmp.absolutePath).apply {
                        setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(rotationDeg).toString())
                        setAttribute(ExifInterface.TAG_SOFTWARE, "HNCS Film Camera ($styleTag)")
                        saveAttributes()
                    }
                }
            }
            return writeToMediaStore(
                context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                fileName, "image/jpeg", "${Environment.DIRECTORY_PICTURES}/HncsCamera"
            ) { out -> tmp.inputStream().use { it.copyTo(out) } }
        } finally {
            tmp.delete()
        }
    }

    fun saveDngBufferToGallery(
        context: Context,
        chars: CameraCharacteristics,
        result: TotalCaptureResult,
        bayerBuffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rotationDeg: Int
    ) {
        val fileName = "HNCS_RAW_${nowTag()}.dng"
        bayerBuffer.rewind()
        writeToMediaStore(
            context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            fileName, "image/x-adobe-dng", "${Environment.DIRECTORY_PICTURES}/HncsCamera"
        ) { out ->
            DngCreator(chars, result).use { creator ->
                creator.setOrientation(exifOrientation(rotationDeg))
                creator.writeByteBuffer(out, android.util.Size(width, height), bayerBuffer, 0L)
            }
        }
    }

    fun saveVideoToGallery(context: Context, videoFile: File, styleTag: String): Uri {
        val fileName = "HNCS_VID_${safeTag(styleTag)}_${nowTag()}.mp4"
        return try {
            writeToMediaStore(
                context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                fileName, "video/mp4", "${Environment.DIRECTORY_MOVIES}/HncsCamera"
            ) { out -> videoFile.inputStream().use { it.copyTo(out) } }
        } finally {
            videoFile.delete()
        }
    }

    private fun writeToMediaStore(
        context: Context,
        collectionUri: Uri,
        name: String,
        mime: String,
        relPath: String,
        writer: (OutputStream) -> Unit
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collectionUri, values) ?: error("无法写入系统媒体库")
        resolver.openOutputStream(uri)?.use(writer)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
        return uri
    }

    private fun exifOrientation(deg: Int): Int = when ((deg % 360 + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }
}
