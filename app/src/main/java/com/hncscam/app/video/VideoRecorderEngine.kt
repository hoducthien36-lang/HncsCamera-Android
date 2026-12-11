package com.hncscam.app.video

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class StartedRecording(
    val inputSurface: Surface,
    val width: Int,
    val height: Int,
    val qualityLabel: String
)

/**
 * Hardware-accelerated HEVC/H.265 4K & 1080p60 graded video recorder tuned for Snapdragon 8 Elite Gen 5.
 */
class VideoRecorderEngine(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var tempFile: File? = null
    private fun nowTag(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private fun safeTag(raw: String): String = raw.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(20).ifEmpty { "VID" }

    private data class VideoSpec(
        val w: Int,
        val h: Int,
        val fps: Int,
        val bitrate: Int,
        val encoder: Int,
        val label: String
    )

    fun start(withAudio: Boolean, styleTag: String): StartedRecording {
        stopAndDiscard()
        val file = File(context.cacheDir, "HNCS_VID_${safeTag(styleTag)}_${nowTag()}.mp4")
        tempFile = file

        val specs = listOf(
            VideoSpec(2160, 3840, 30, 42_000_000, MediaRecorder.VideoEncoder.HEVC, "4K HEVC"),
            VideoSpec(1080, 1920, 60, 24_000_000, MediaRecorder.VideoEncoder.HEVC, "1080p60 HEVC"),
            VideoSpec(1080, 1920, 30, 16_000_000, MediaRecorder.VideoEncoder.H264, "1080p"),
            VideoSpec(720,  1280, 30,  8_000_000, MediaRecorder.VideoEncoder.H264, "720p")
        )

        var lastErr: Exception? = null
        for (spec in specs) {
            val mr = createMediaRecorder()
            try {
                if (withAudio) mr.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setOutputFile(file.absolutePath)
                mr.setVideoEncodingBitRate(spec.bitrate)
                mr.setVideoFrameRate(spec.fps)
                mr.setVideoSize(spec.w, spec.h)
                mr.setVideoEncoder(spec.encoder)
                if (withAudio) {
                    mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    mr.setAudioEncodingBitRate(192_000)
                    mr.setAudioSamplingRate(48_000)
                }
                mr.prepare()
                val surface = mr.surface
                mr.start()
                recorder = mr
                return StartedRecording(surface, spec.w, spec.h, spec.label)
            } catch (e: Exception) {
                lastErr = e
                runCatching { mr.reset(); mr.release() }
            }
        }
        file.delete()
        tempFile = null
        throw RuntimeException("初始化录像编码器失败: ${lastErr?.message}")
    }

    fun stopAndReturnFile(): File? {
        val mr = recorder ?: return null
        recorder = null
        val file = tempFile
        tempFile = null
        return try {
            mr.stop()
            file?.takeIf { it.exists() && it.length() > 1024L }
        } catch (_: Exception) {
            file?.delete()
            null
        } finally {
            runCatching { mr.reset(); mr.release() }
        }
    }

    fun stopAndDiscard() {
        val mr = recorder
        recorder = null
        if (mr != null) {
            runCatching { mr.stop() }
            runCatching { mr.reset(); mr.release() }
        }
        tempFile?.delete()
        tempFile = null
    }

    @Suppress("DEPRECATION")
    private fun createMediaRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
}
