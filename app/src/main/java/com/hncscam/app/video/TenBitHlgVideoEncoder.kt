package com.hncscam.app.video

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.os.Build
import android.view.Surface
import androidx.annotation.RequiresApi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * True End-to-End 10-bit BT.2020 HLG10 Hardware Video Encoder (Android 13+ / Snapdragon 8 Elite Gen 5).
 * Receives 10-bit HLG10 frames directly from Camera2 OutputConfiguration(DynamicRangeProfiles.HLG10)
 * via MediaCodec HEVCProfileMain10 + COLOR_STANDARD_BT2020 + COLOR_TRANSFER_HLG, muxed with AAC audio.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class TenBitHlgVideoEncoder(private val context: Context) {

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var outFile: File? = null

    private val running = AtomicBoolean(false)
    private var muxerStarted = false
    private var videoTrack = -1
    private var audioTrack = -1
    private var hasAudio = false
    private val muxerLock = Any()

    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null
    private fun nowTag(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    companion object {
        fun isApvHardwareEncoderAvailable(): Boolean {
            if (Build.VERSION.SDK_INT < 36) return false
            return runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                list.any { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals("video/apv", ignoreCase = true) }
                }
            }.getOrDefault(false)
        }
    }

    @SuppressLint("MissingPermission")
    fun start(withAudio: Boolean, rotationHintDeg: Int, preferApv: Boolean = false): StartedRecording {
        stopAndDiscard()
        val file = File(context.cacheDir, "HNCS_${if (preferApv) "APV" else "HLG10"}_${nowTag()}.mp4")
        outFile = file
        hasAudio = withAudio
        muxerStarted = false
        videoTrack = -1
        audioTrack = -1

        // Landscape sensor sizes (orientation hint tells player to display upright without rotating 10-bit YUV!)
        data class ProSpec(val mime: String, val w: Int, val h: Int, val bitrate: Int, val label: String, val isApv: Boolean)
        val specs = buildList {
            if (preferApv && Build.VERSION.SDK_INT >= 36 && isApvHardwareEncoderAvailable()) {
                add(ProSpec(MediaFormat.MIMETYPE_VIDEO_APV, 3840, 2160, 120_000_000, "4K APV 母带", true))
                add(ProSpec(MediaFormat.MIMETYPE_VIDEO_APV, 1920, 1080,  65_000_000, "1080p APV 母带", true))
            }
            add(ProSpec(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160, 52_000_000, "4K 10-bit HLG", false))
            add(ProSpec(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080, 28_000_000, "1080p 10-bit HLG", false))
        }
        var configuredCodec: MediaCodec? = null
        var chosenW = 1920; var chosenH = 1080; var label = "1080p 10-bit HLG"

        for (sp in specs) {
            val codec = runCatching { MediaCodec.createEncoderByType(sp.mime) }.getOrNull() ?: continue
            try {
                val fmt = MediaFormat.createVideoFormat(sp.mime, sp.w, sp.h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, sp.bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    if (!sp.isApv) {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    }
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                }
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                configuredCodec = codec
                chosenW = sp.w; chosenH = sp.h; label = sp.label
                break
            } catch (_: Exception) {
                runCatching { codec.release() }
            }
        }
        val vCodec = configuredCodec ?: error("设备编码器不支持 10-bit HLG10")
        videoCodec = vCodec
        val surf = vCodec.createInputSurface()
        inputSurface = surf

        val m = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
            setOrientationHint(((rotationHintDeg % 360) + 360) % 360)
        }
        muxer = m

        if (withAudio) {
            var tempRec: AudioRecord? = null
            var tempCodec: MediaCodec? = null
            runCatching {
                val sampleRate = 48_000
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    .coerceAtLeast(4096)
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2
                )
                tempRec = rec
                check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord 未就绪" }
                val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
                }
                val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                tempCodec = aCodec
                aCodec.configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                audioRecord = rec
                audioCodec = aCodec
            }.onFailure {
                runCatching { tempRec?.release() }
                runCatching { tempCodec?.release() }
                hasAudio = false
            }
        }

        running.set(true)
        vCodec.start()
        if (hasAudio) {
            audioCodec?.start()
            audioRecord?.startRecording()
        }

        videoDrainThread = Thread({ drainVideoLoop(vCodec) }, "Hlg10VideoDrain").apply { start() }
        if (hasAudio) {
            audioThread = Thread({ recordAndDrainAudioLoop() }, "Hlg10AudioLoop").apply { start() }
        }

        return StartedRecording(surf, chosenW, chosenH, label)
    }

    private fun tryStartMuxerLocked() {
        if (muxerStarted) return
        val ready = (videoTrack >= 0) && (!hasAudio || audioTrack >= 0)
        if (ready) {
            muxer?.start()
            muxerStarted = true
        }
    }

    private fun drainVideoLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var eosDrains = 0
        while (running.get() || eosDrains < 16) {
            if (!running.get()) eosDrains++
            val idx = runCatching { codec.dequeueOutputBuffer(info, 15_000L) }.getOrDefault(-1)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (videoTrack < 0) {
                            videoTrack = muxer?.addTrack(codec.outputFormat) ?: -1
                            tryStartMuxerLocked()
                        }
                    }
                }
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrack >= 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer?.writeSampleData(videoTrack, buf, info)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
                !running.get() -> break
            }
        }
    }

    private fun recordAndDrainAudioLoop() {
        val rec = audioRecord ?: return
        val codec = audioCodec ?: return
        val pcm = ByteArray(4096)
        val info = MediaCodec.BufferInfo()
        val startNs = System.nanoTime()

        while (running.get()) {
            val read = rec.read(pcm, 0, pcm.size)
            if (read > 0) {
                val inIdx = runCatching { codec.dequeueInputBuffer(10_000L) }.getOrDefault(-1)
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)
                    inBuf?.clear()
                    inBuf?.put(pcm, 0, read)
                    val ptsUs = (System.nanoTime() - startNs) / 1000L
                    codec.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                }
            }
            while (true) {
                val outIdx = runCatching { codec.dequeueOutputBuffer(info, 0L) }.getOrDefault(-1)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(muxerLock) {
                        if (audioTrack < 0) {
                            audioTrack = muxer?.addTrack(codec.outputFormat) ?: -1
                            tryStartMuxerLocked()
                        }
                    }
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrack >= 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer?.writeSampleData(audioTrack, outBuf, info)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                } else break
            }
        }
    }

    fun stopAndReturnFile(): File? {
        if (!running.compareAndSet(true, false) && videoCodec == null) return null
        runCatching { videoCodec?.signalEndOfInputStream() }
        runCatching { videoDrainThread?.join(1500L) }
        runCatching { audioThread?.join(800L) }
        videoDrainThread = null; audioThread = null

        runCatching { audioRecord?.stop(); audioRecord?.release() }
        runCatching { audioCodec?.stop(); audioCodec?.release() }
        runCatching { videoCodec?.stop(); videoCodec?.release() }
        runCatching { inputSurface?.release() }
        synchronized(muxerLock) {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            muxerStarted = false
        }
        audioRecord = null; audioCodec = null; videoCodec = null; inputSurface = null; muxer = null

        val f = outFile
        outFile = null
        return f?.takeIf { it.exists() && it.length() > 4096L }
    }

    fun stopAndDiscard() {
        stopAndReturnFile()?.delete()
    }
}
