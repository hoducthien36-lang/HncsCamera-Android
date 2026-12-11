package com.hncscam.app.gl

import android.graphics.Bitmap
import android.graphics.Gainmap
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.opengl.*
import android.os.Build
import com.hncscam.app.ai.Depth3DEngine
import com.hncscam.app.ai.DepthMap3D
import com.hncscam.app.ai.NeuralPortraitEngine
import com.hncscam.app.ai.LiteRtNpuEngine
import com.hncscam.app.ai.NpuResidualMap
import com.hncscam.app.ai.OpticalBokehMode
import com.hncscam.app.camera.RawFrameSnapshot
import com.hncscam.app.color.ActiveColorProfile
import com.hncscam.app.color.RawShaderParams
import com.hncscam.app.nativecore.HncsNativeCore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

data class DevelopedPhotoResult(
    val bitmap: Bitmap,
    val alreadyRotatedUpright: Boolean,
    val hasUltraHdrGainmap: Boolean,
    val appliedNeuralPortrait: Boolean,
    val npuBackendTag: String? = null,
    val appliedMixedWb: Boolean = false,
    val depthMap: DepthMap3D? = null,
    val mergeEngineTag: String? = null
)

class OffscreenGpuDeveloper {

    companion object {
        private const val METER_W = 96
        private const val METER_H = 72
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var burstPrepProgram = 0
    private var hdrFloatPrepProgram = 0
    private var mfsrToProProgram = 0
    private var rcdGreenProgram = 0
    private var rcdChromaProgram = 0
    private var meterProgram = 0
    private var gradeProgram = 0
    private var gainMapProgram = 0
    private var npuBlendProgram = 0
    private var mixedWbProxyProgram = 0
    private var depth3dProgram = 0
    private var psEnhanceProgram = 0
    private var jpegProgram = 0
    private var dummy2dTex = 0
    private var dummy3dTex = 0
    private var dummyU16Tex = 0
    private var useHalfFloatFbo = false
    private var maxGlTextureSize = 8192
    private var initialized = false
    private val quadBuffer = GlKit.createQuadBuffer()

    private fun ensureInitialized() {
        if (initialized) return
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)

        val cfgAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, IntArray(1), 0)
        val config = configs[0] ?: error("Unable to choose EGL3 config")

        eglContext = EGL14.eglCreateContext(
            eglDisplay, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        eglSurface = EGL14.eglCreatePbufferSurface(
            eglDisplay, config,
            intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        useHalfFloatFbo = GlKit.supportsHalfFloatFbo()
        val maxTex = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        if (maxTex[0] >= 4096) maxGlTextureSize = maxTex[0]
        burstPrepProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.HDR_BURST_PREP_SHADER)
        hdrFloatPrepProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.HDR_FLOAT_PREP_SHADER)
        mfsrToProProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.MFSR_RGB_TO_PROPHOTO_SHADER)
        rcdGreenProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.RCD_GREEN_PASS_SHADER)
        rcdChromaProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.RCD_CHROMA_DEFRINGE_SHADER)
        meterProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.METER_LUMA_SHADER)
        gradeProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.RAW_GRADE_PASS2_SHADER)
        gainMapProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.ULTRA_HDR_GAINMAP_SHADER)
        npuBlendProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.NPU_RESIDUAL_BLEND_SHADER)
        mixedWbProxyProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.MIXED_WB_PROXY_SHADER)
        depth3dProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.DEPTH3D_BOKEH_RELIGHT_SHADER)
        psEnhanceProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.PS_ENHANCE_STUDIO_SHADER)
        jpegProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.JPEG_STYLIZE_FRAGMENT_SHADER)
        dummy2dTex = GlKit.createDummy2dTexture()
        dummy3dTex = GlKit.createDummy3dTexture()
        dummyU16Tex = createDummyU16Texture()
        initialized = true
    }

    private fun createDummyU16Texture(): Int {
        val px = ByteBuffer.allocateDirect(2).order(ByteOrder.nativeOrder()).apply { putShort(0); position(0) }
        val tex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI, 1, 1, 0, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, px)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return tex
    }

    fun developRawBurst(
        frames: List<RawFrameSnapshot>,
        params: RawShaderParams,
        profile: ActiveColorProfile,
        userEv: Float,
        rawZoom: Float,
        rotateDeg: Int,
        electronicNdMode: Boolean,
        enableUltraHdr: Boolean,
        enableNpuDenoise: Boolean,
        enableMixedWb: Boolean,
        npuEngine: LiteRtNpuEngine,
        bokehMode: OpticalBokehMode,
        portraitEngine: NeuralPortraitEngine,
        focusNormX: Float,
        focusNormY: Float,
        halationStrength: Float = 0f
    ): DevelopedPhotoResult {
        require(frames.isNotEmpty()) { "空 RAW 帧列表" }
        ensureInitialized()
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val refBundle = frames[0]
        val w = refBundle.width
        val h = refBundle.height
        val maxFrames = if (electronicNdMode) 12 else 6
        val usableFrames = frames.filter { it.width == w && it.height == h }.take(maxFrames)
        val frameCount = usableFrames.size

        val normRot = ((rotateDeg % 360) + 360) % 360
        val rawOutW = if (normRot == 90 || normRot == 270) h else w
        val rawOutH = if (normRot == 90 || normRot == 270) w else h
        val texScale = (maxGlTextureSize.toFloat() / maxOf(rawOutW, rawOutH)).coerceAtMost(1f)
        val outW = (rawOutW * texScale).toInt().coerceAtLeast(64)
        val outH = (rawOutH * texScale).toInt().coerceAtLeast(64)

        // Upload up to 6 RAW frames + L2 sub-pixel motion maps
        val ownedTex = mutableListOf<Int>()
        val gpuFrames = if (frameCount <= 6) usableFrames else List(6) { k ->
            val idx = ((k.toFloat() / 5f) * (frameCount - 1)).toInt().coerceIn(0, frameCount - 1)
            usableFrames[idx]
        }
        val gpuCount = gpuFrames.size

        val refExpProduct = refBundle.exposureTimeNs.toDouble() * refBundle.isoSensitivity.coerceAtLeast(1).toDouble()
        val expRatios = FloatArray(gpuCount) { i ->
            if (i == 0) 1.0f else {
                val altP = gpuFrames[i].exposureTimeNs.toDouble() * gpuFrames[i].isoSensitivity.coerceAtLeast(1).toDouble()
                if (altP > 1.0) (refExpProduct / altP).toFloat().coerceIn(0.25f, 8.0f) else 1.0f
            }
        }
        val hasBracketHighlight = expRatios.any { it > 1.45f }

        var logPacked = !useHalfFloatFbo || (w.toLong() * h.toLong() > 24_000_000L)
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val workFbo = fbos[0]

        var linearProTex = createHdrFboTexture(w, h, !logPacked)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, workFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, linearProTex, 0)
        if (!logPacked && GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GlKit.deleteTextures(linearProTex)
            logPacked = true
            linearProTex = createHdrFboTexture(w, h, false)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, linearProTex, 0)
        }
        ownedTex.add(linearProTex)

        val lsmTex = uploadLensShadingMap(refBundle.captureResult).also { if (it != 0) ownedTex.add(it) }
        val baseGain = params.exposureGain * 2.0.pow(profile.dcpExposureOffsetEv.toDouble()).toFloat()

        var effectivePass2Zoom = rawZoom.coerceAtLeast(1.0f)
        var mergeEngineTag: String? = null

        return try {
            val frameBufArray = Array(gpuCount) { i -> gpuFrames[i].bayerBuffer }

            // === CEILING PATH A: Rust Wronski (SIGGRAPH 2019) Multi-Frame Sub-Pixel Bayer Splatting (Zoom >= 1.8x!) ===
            val tryMfsr = HncsNativeCore.isLoaded && !electronicNdMode && !refBundle.isFullMaxRes &&
                gpuCount >= 3 && rawZoom >= 1.8f && (w.toLong() * h.toLong() <= 16_000_000L)
            var didMfsr = false

            if (tryMfsr) {
                val mfsrOutW = (w / 2).coerceAtLeast(1280).coerceAtMost(w)
                val mfsrOutH = (h / 2).coerceAtLeast(960).coerceAtMost(h)
                val splatBuf = ByteBuffer.allocateDirect(mfsrOutW * mfsrOutH * 16).order(ByteOrder.nativeOrder())
                val ok = HncsNativeCore.nativeMfsrBayerSplat(
                    frameBufArray, expRatios, w, h,
                    params.cfaPattern, params.blackLevel, params.whiteLevel, params.wbGains,
                    params.noiseS, params.noiseO, rawZoom, mfsrOutW, mfsrOutH, splatBuf
                )
                if (ok) {
                    splatBuf.rewind()
                    val mfsrTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR).also { ownedTex.add(it) }
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mfsrTex)
                    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
                    GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, mfsrOutW, mfsrOutH, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, splatBuf)

                    GLES30.glViewport(0, 0, w, h)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, workFbo)
                    GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, linearProTex, 0)
                    GLES30.glUseProgram(mfsrToProProgram)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(mfsrToProProgram, "uBaseExposureGain"), baseGain)
                    GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(mfsrToProProgram, "uCamToProPhoto"), 1, false, params.camToProPhotoColMajor, 0)
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(mfsrToProProgram, "uLogEncodeOutput"), if (logPacked) 1 else 0)
                    GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, mfsrTex, mfsrToProProgram, "uMfsrRgbTex")
                    GlKit.drawQuad(quadBuffer)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

                    effectivePass2Zoom = 1.0f
                    didMfsr = true
                    mergeEngineTag = "多帧超分"
                }
            }

            if (!didMfsr) {
                val mergedCfaTex = createHdrFboTexture(w, h, !logPacked).also { ownedTex.add(it) }
                val greenCfaTex = createHdrFboTexture(w, h, !logPacked).also { ownedTex.add(it) }

                // === CEILING PATH B: Rust 8x8 2D DCT-II Frequency-Domain Wiener Merge (+ Mixed Exposure Bracketing!) ===
                val tryRustDct = HncsNativeCore.isLoaded && !electronicNdMode && !refBundle.isFullMaxRes &&
                    gpuCount >= 2 && (w.toLong() * h.toLong() <= 18_000_000L)
                var didRustDct = false

                if (tryRustDct) {
                    val motBufs = Array(gpuCount - 1) { i ->
                        val mb = ByteBuffer.allocateDirect(8 * 6 * 4).order(ByteOrder.nativeOrder())
                        val aligned = HncsNativeCore.nativeAlignRawFrame(
                            gpuFrames[0].bayerBuffer, gpuFrames[i + 1].bayerBuffer, w, h, mb
                        )
                        if (!aligned) {
                            for (k in 0 until 48) { mb.put(127); mb.put(127); mb.put(0); mb.put(-1) }
                        }
                        mb.rewind()
                        mb
                    }
                    val hdrBayerBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                    val mergedOk = HncsNativeCore.nativeMergeBracketedDct(
                        frameBufArray, motBufs, expRatios, w, h,
                        params.blackLevel, params.whiteLevel, params.noiseS, params.noiseO,
                        hdrBayerBuf
                    )
                    if (mergedOk) {
                        hdrBayerBuf.rewind()
                        val hdrBayerTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST).also { ownedTex.add(it) }
                        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hdrBayerTex)
                        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
                        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R32F, w, h, 0, GLES30.GL_RED, GLES30.GL_FLOAT, hdrBayerBuf)

                        GLES30.glViewport(0, 0, w, h)
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, workFbo)
                        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, mergedCfaTex, 0)
                        GLES30.glUseProgram(hdrFloatPrepProgram)
                        GLES30.glUniform1i(GLES30.glGetUniformLocation(hdrFloatPrepProgram, "uHasLensShading"), if (lsmTex != 0) 1 else 0)
                        GLES30.glUniform2i(GLES30.glGetUniformLocation(hdrFloatPrepProgram, "uRawSize"), w, h)
                        GLES30.glUniform1i(GLES30.glGetUniformLocation(hdrFloatPrepProgram, "uCfaPattern"), params.cfaPattern)
                        GLES30.glUniform3fv(GLES30.glGetUniformLocation(hdrFloatPrepProgram, "uWbGains"), 1, params.wbGains, 0)
                        GLES30.glUniform1i(GLES30.glGetUniformLocation(hdrFloatPrepProgram, "uLogEncodeOutput"), if (logPacked) 1 else 0)
                        GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, hdrBayerTex, hdrFloatPrepProgram, "uHdrBayerTex")
                        GlKit.bindTexture(1, GLES30.GL_TEXTURE_2D, if (lsmTex != 0) lsmTex else dummy2dTex, hdrFloatPrepProgram, "uLensShadingTex")
                        GlKit.drawQuad(quadBuffer)

                        didRustDct = true
                        mergeEngineTag = if (hasBracketHighlight) "DCT包围HDR+" else "DCT频域融合"
                    }
                }

                // === PATH C: GPU Pass 0 (Single Frame, 50MP Full-Sensor, or 12-Frame Electronic ND) ===
                if (!didRustDct) {
                    val rawTexIds = IntArray(6) { dummyU16Tex }
                    val motionTexIds = IntArray(5) { dummy2dTex }
                    for (i in 0 until gpuCount) {
                        val t = uploadRawSnapshotTexture(gpuFrames[i])
                        rawTexIds[i] = t; ownedTex.add(t)
                        if (i > 0) {
                            val mt = BurstAligner.buildMotionTexture(gpuFrames[0], gpuFrames[i])
                            motionTexIds[i - 1] = mt; ownedTex.add(mt)
                        }
                    }

                    GLES30.glViewport(0, 0, w, h)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, workFbo)
                    GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, mergedCfaTex, 0)
                    GLES30.glUseProgram(burstPrepProgram)
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(burstPrepProgram, "uFrameCount"), gpuCount)
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(burstPrepProgram, "uElectronicNdMode"), if (electronicNdMode) 1 else 0)
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(burstPrepProgram, "uHasLensShading"), if (lsmTex != 0) 1 else 0)
                    GLES30.glUniform2i(GLES30.glGetUniformLocation(burstPrepProgram, "uRawSize"), w, h)
                    GLES30.glUniform4fv(GLES30.glGetUniformLocation(burstPrepProgram, "uBlackLevel"), 1, params.blackLevel, 0)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(burstPrepProgram, "uWhiteLevel"), params.whiteLevel)
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(burstPrepProgram, "uCfaPattern"), params.cfaPattern)
                    GLES30.glUniform3fv(GLES30.glGetUniformLocation(burstPrepProgram, "uWbGains"), 1, params.wbGains, 0)
                    GLES30.glUniform2f(GLES30.glGetUniformLocation(burstPrepProgram, "uNoiseModel"), params.noiseS, params.noiseO)
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(burstPrepProgram, "uLogEncodeOutput"), if (logPacked) 1 else 0)

                    GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, rawTexIds[0], burstPrepProgram, "uRawRef")
                    GlKit.bindTexture(1, GLES30.GL_TEXTURE_2D, rawTexIds[1], burstPrepProgram, "uRawAlt1")
                    GlKit.bindTexture(2, GLES30.GL_TEXTURE_2D, rawTexIds[2], burstPrepProgram, "uRawAlt2")
                    GlKit.bindTexture(3, GLES30.GL_TEXTURE_2D, rawTexIds[3], burstPrepProgram, "uRawAlt3")
                    GlKit.bindTexture(4, GLES30.GL_TEXTURE_2D, rawTexIds[4], burstPrepProgram, "uRawAlt4")
                    GlKit.bindTexture(5, GLES30.GL_TEXTURE_2D, rawTexIds[5], burstPrepProgram, "uRawAlt5")
                    GlKit.bindTexture(6, GLES30.GL_TEXTURE_2D, motionTexIds[0], burstPrepProgram, "uMotion1")
                    GlKit.bindTexture(7, GLES30.GL_TEXTURE_2D, motionTexIds[1], burstPrepProgram, "uMotion2")
                    GlKit.bindTexture(8, GLES30.GL_TEXTURE_2D, motionTexIds[2], burstPrepProgram, "uMotion3")
                    GlKit.bindTexture(9, GLES30.GL_TEXTURE_2D, motionTexIds[3], burstPrepProgram, "uMotion4")
                    GlKit.bindTexture(10, GLES30.GL_TEXTURE_2D, motionTexIds[4], burstPrepProgram, "uMotion5")
                    GlKit.bindTexture(11, GLES30.GL_TEXTURE_2D, if (lsmTex != 0) lsmTex else dummy2dTex, burstPrepProgram, "uLensShadingTex")
                    GlKit.drawQuad(quadBuffer)
                }

                // === PASS 1A: RCD Ratio-Corrected Green ===
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, greenCfaTex, 0)
                GLES30.glUseProgram(rcdGreenProgram)
                GLES30.glUniform2i(GLES30.glGetUniformLocation(rcdGreenProgram, "uRawSize"), w, h)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(rcdGreenProgram, "uCfaPattern"), params.cfaPattern)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(rcdGreenProgram, "uLogEncodedInput"), if (logPacked) 1 else 0)
                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, mergedCfaTex, rcdGreenProgram, "uMergedCfaTex")
                GlKit.drawQuad(quadBuffer)

                // === PASS 1B: RCD Directional Chroma + Highlight Reconstruction + CA Defringe + CAT16 ProPhoto ===
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, linearProTex, 0)
                GLES30.glUseProgram(rcdChromaProgram)
                GLES30.glUniform2i(GLES30.glGetUniformLocation(rcdChromaProgram, "uRawSize"), w, h)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(rcdChromaProgram, "uCfaPattern"), params.cfaPattern)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(rcdChromaProgram, "uBaseExposureGain"), baseGain)
                GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(rcdChromaProgram, "uCamToProPhoto"), 1, false, params.camToProPhotoColMajor, 0)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(rcdChromaProgram, "uLogEncodeOutput"), if (logPacked) 1 else 0)
                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, greenCfaTex, rcdChromaProgram, "uGreenCfaTex")
                GlKit.drawQuad(quadBuffer)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            }

            // === METERING + EDGE-AWARE GUIDED-FILTER HDR ===
            val hdr = computeGuidedFilterHdr(linearProTex, logPacked, userEv, params, gpuCount, effectivePass2Zoom)
            ownedTex.add(hdr.gainTexId)

            // === NPU MIXED WB (~1ms) + RUST BLIND RADIAL LATERAL CA (~1.2ms) ===
            val mixedWbTex = if (enableMixedWb) {
                computeMixedWbTexture(linearProTex, logPacked, hdr.globalGain, effectivePass2Zoom, npuEngine)
                    .also { if (it != 0) ownedTex.add(it) }
            } else 0
            val radialCa = estimateRadialCaOnGpuProxy(linearProTex, logPacked, hdr.globalGain, effectivePass2Zoom)

            // === PASS 2: Anscombe Denoise + Guided HDR + Mixed-Illuminant WB + Wronski Zoom SR + Dual-LUT + Hasselblad RGB ===
            val hsvDayTex = profile.hsvLookDay.uploadToCurrentGlContext().also { ownedTex.add(it) }
            val hsvTungTex = if (profile.hsvLookTung === profile.hsvLookDay) hsvDayTex
                else profile.hsvLookTung.uploadToCurrentGlContext().also { ownedTex.add(it) }
            val curveTex = (profile.dcpToneCurve?.uploadToCurrentGlContext() ?: 0).also { if (it != 0) ownedTex.add(it) }
            val lutTex = (profile.externalRgbLut?.uploadToCurrentGlContext() ?: 0).also { if (it != 0) ownedTex.add(it) }

            var finalSdr = renderToBitmap(outW, outH) {
                GLES30.glUseProgram(gradeProgram)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(gradeProgram, "uLogEncodedInput"), if (logPacked) 1 else 0)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(gradeProgram, "uTexelSize"), 1f / w, 1f / h)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProgram, "uGlobalGain"), hdr.globalGain)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProgram, "uDetailBoost"), 1.09f)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProgram, "uSigmaAnscombe"), hdr.sigmaAnscombe)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProgram, "uRawZoom"), effectivePass2Zoom)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(gradeProgram, "uRotateDeg"), normRot)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(gradeProgram, "uUseMixedWb"), if (mixedWbTex != 0) 1 else 0)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(gradeProgram, "uCaRadialRB"), radialCa[0], radialCa[1])
                GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProgram, "uHalationStrength"), halationStrength.coerceIn(0f, 1f))

                uploadColorUniforms(gradeProgram, profile, params.illuminantDayWeight, curveTex, lutTex)

                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, linearProTex, gradeProgram, "uLinearProTex")
                GlKit.bindTexture(1, GLES30.GL_TEXTURE_2D, hdr.gainTexId, gradeProgram, "uLocalGainTex")
                GlKit.bindTexture(2, GLES30.GL_TEXTURE_3D, hsvDayTex, gradeProgram, "uHsvLookDayTex")
                GlKit.bindTexture(3, GLES30.GL_TEXTURE_3D, hsvTungTex, gradeProgram, "uHsvLookTungTex")
                GlKit.bindTexture(4, GLES30.GL_TEXTURE_2D, if (curveTex != 0) curveTex else dummy2dTex, gradeProgram, "uToneCurveTex")
                GlKit.bindTexture(5, GLES30.GL_TEXTURE_3D, if (lutTex != 0) lutTex else dummy3dTex, gradeProgram, "uCubeLutTex")
                GlKit.bindTexture(6, GLES30.GL_TEXTURE_2D, if (mixedWbTex != 0) mixedWbTex else dummy2dTex, gradeProgram, "uMixedWbTex")
                GlKit.drawQuad(quadBuffer)
            }

            // === PASS 2B: Real Snapdragon Hexagon NPU / Adreno GPU Neural Multi-Scale Denoising ===
            var npuTag: String? = null
            if (enableNpuDenoise) {
                val npuRes = npuEngine.computeDenoiseResidual(finalSdr, hdr.sigmaAnscombe)
                if (npuRes != null) {
                    val denoised = applyNpuResidualBlend(finalSdr, npuRes, strength = 0.85f)
                    finalSdr.recycle()
                    finalSdr = denoised
                    npuTag = npuRes.backendName
                }
            }

            // === PASS 3A: Universal Continuous 3D Depth + Variable-Aperture Bokeh + 3D Relighting ===
            val depth3d = Depth3DEngine.estimateDepth(finalSdr, portraitEngine, focusNormX, focusNormY)
            var appliedNeural = depth3d.hasNeuralSubject
            if (bokehMode != OpticalBokehMode.OFF || depth3d.hasNeuralSubject) {
                val blurRadius = if (bokehMode != OpticalBokehMode.OFF) 16.5f else 0f
                val relight = if (depth3d.hasNeuralSubject) 0.25f else 0.0f
                val refined = renderDepth3dBokehRelight(
                    uprightPhoto = finalSdr,
                    depthMap = depth3d,
                    focusDepth = depth3d.focusDepth,
                    apertureBlurPx = blurRadius,
                    bokehMode = bokehMode,
                    relightStrength = relight,
                    lightAngleRad = 0.65f
                )
                finalSdr.recycle()
                finalSdr = refined
            }

            // === PASS 3B: Android 14+ Native Ultra HDR GainMap (lights up iQOO 15 6000-nit M14 OLED!) ===
            var hasGainmap = false
            if (enableUltraHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val gainBmp = renderUltraHdrGainMap(
                    linearProTex, hdr.gainTexId, finalSdr,
                    logPacked, hdr.globalGain, effectivePass2Zoom, normRot,
                    (outW / 4).coerceAtLeast(64), (outH / 4).coerceAtLeast(64)
                )
                runCatching {
                    val gm = Gainmap(gainBmp).apply {
                        setRatioMin(1.0f, 1.0f, 1.0f)
                        setRatioMax(4.0f, 4.0f, 4.0f)
                        setGamma(1.0f, 1.0f, 1.0f)
                        setEpsilonSdr(0.015625f, 0.015625f, 0.015625f)
                        setEpsilonHdr(0.015625f, 0.015625f, 0.015625f)
                        minDisplayRatioForHdrTransition = 1.0f
                        displayRatioForFullHdr = 4.0f
                    }
                    finalSdr.gainmap = gm
                    hasGainmap = true
                }.onFailure {
                    gainBmp.recycle()
                }
            }

            DevelopedPhotoResult(
                bitmap = finalSdr,
                alreadyRotatedUpright = true,
                hasUltraHdrGainmap = hasGainmap,
                appliedNeuralPortrait = appliedNeural,
                npuBackendTag = npuTag,
                appliedMixedWb = (mixedWbTex != 0),
                depthMap = depth3d,
                mergeEngineTag = mergeEngineTag
            )
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, fbos, 0)
            GlKit.deleteTextures(*ownedTex.toIntArray())
        }
    }

    private fun estimateRadialCaOnGpuProxy(
        linearProTex: Int,
        logPacked: Boolean,
        globalGain: Float,
        rawZoom: Float
    ): FloatArray {
        if (!HncsNativeCore.isLoaded) return floatArrayOf(0f, 0f)
        val pw = 160; val ph = 120
        val proxyTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, proxyTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, pw, ph, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, proxyTex, 0)

        val bytes = ByteBuffer.allocateDirect(pw * ph * 4).order(ByteOrder.nativeOrder())
        try {
            GLES30.glViewport(0, 0, pw, ph)
            GLES30.glUseProgram(mixedWbProxyProgram)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(mixedWbProxyProgram, "uLogEncodedInput"), if (logPacked) 1 else 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(mixedWbProxyProgram, "uGlobalGain"), globalGain)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(mixedWbProxyProgram, "uRawZoom"), rawZoom.coerceAtLeast(1.0f))
            GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, linearProTex, mixedWbProxyProgram, "uLinearProTex")
            GlKit.drawQuad(quadBuffer)
            GLES30.glFinish()
            GLES30.glReadPixels(0, 0, pw, ph, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bytes)
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, fbos, 0)
            GlKit.deleteTextures(proxyTex)
        }
        return HncsNativeCore.nativeEstimateRadialCaRgba(bytes, pw, ph) ?: floatArrayOf(0f, 0f)
    }

    /**
     * Public GPU renderer for PS / Adobe Camera Raw Enhance Studio:
     * Applies Rust radial Lateral CA + Axial Defringe + NPU AI Denoise (0..1) + ACR Raw Details!
     */
    fun renderPsEnhance(
        source: Bitmap,
        npuResidual: NpuResidualMap?,
        caRadialRB: FloatArray,
        caAmount: Float,
        denoiseAmount: Float,
        detailBoost: Float
    ): Bitmap {
        ensureInitialized()
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val scale = (maxGlTextureSize.toFloat() / maxOf(source.width, source.height)).coerceAtMost(1f)
        val safeSrc = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(source, (source.width * scale).toInt(), (source.height * scale).toInt(), true)
        } else source

        val photoTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, safeSrc, 0)

        var resTex = 0
        if (npuResidual != null) {
            npuResidual.rgbaBytes.rewind()
            resTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, resTex)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                npuResidual.width, npuResidual.height, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, npuResidual.rgbaBytes
            )
        }

        return try {
            renderToBitmap(safeSrc.width, safeSrc.height) {
                GLES30.glUseProgram(psEnhanceProgram)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(psEnhanceProgram, "uTexelSize"), 1f / safeSrc.width, 1f / safeSrc.height)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(psEnhanceProgram, "uCaRadialRB"), caRadialRB[0], caRadialRB[1])
                GLES30.glUniform1f(GLES30.glGetUniformLocation(psEnhanceProgram, "uCaAmount"), caAmount.coerceIn(0f, 1f))
                GLES30.glUniform1f(GLES30.glGetUniformLocation(psEnhanceProgram, "uDenoiseAmount"), denoiseAmount.coerceIn(0f, 1f))
                GLES30.glUniform1f(GLES30.glGetUniformLocation(psEnhanceProgram, "uDetailBoost"), detailBoost.coerceIn(0f, 0.35f))
                GLES30.glUniform1i(GLES30.glGetUniformLocation(psEnhanceProgram, "uHasNpuResidual"), if (resTex != 0) 1 else 0)
                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, photoTex, psEnhanceProgram, "uPhotoTex")
                GlKit.bindTexture(1, GLES30.GL_TEXTURE_2D, if (resTex != 0) resTex else dummy2dTex, psEnhanceProgram, "uResidualTex")
                GlKit.drawQuad(quadBuffer)
            }
        } finally {
            GlKit.deleteTextures(photoTex, resTex)
            if (safeSrc !== source) safeSrc.recycle()
        }
    }

    private fun computeMixedWbTexture(
        linearProTex: Int,
        logPacked: Boolean,
        globalGain: Float,
        rawZoom: Float,
        engine: LiteRtNpuEngine
    ): Int {
        val sz = LiteRtNpuEngine.WB_INPUT_SIZE
        val proxyTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, proxyTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, sz, sz, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, proxyTex, 0)

        val bytes = ByteBuffer.allocateDirect(sz * sz * 4).order(ByteOrder.nativeOrder())
        try {
            GLES30.glViewport(0, 0, sz, sz)
            GLES30.glUseProgram(mixedWbProxyProgram)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(mixedWbProxyProgram, "uLogEncodedInput"), if (logPacked) 1 else 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(mixedWbProxyProgram, "uGlobalGain"), globalGain)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(mixedWbProxyProgram, "uRawZoom"), rawZoom.coerceAtLeast(1.0f))
            GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, linearProTex, mixedWbProxyProgram, "uLinearProTex")
            GlKit.drawQuad(quadBuffer)
            GLES30.glFinish()
            GLES30.glReadPixels(0, 0, sz, sz, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bytes)
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, fbos, 0)
            GlKit.deleteTextures(proxyTex)
        }
        return engine.inferMixedWbTexture(bytes)
    }

    /**
     * Public GPU renderer for Universal 3D Depth Bokeh + 3D Normal Relighting.
     * Used both inside capture pipeline AND in RefocusStudioActivity for full-res export!
     */
    fun renderDepth3dBokehRelight(
        uprightPhoto: Bitmap,
        depthMap: DepthMap3D,
        focusDepth: Float,
        apertureBlurPx: Float,
        bokehMode: OpticalBokehMode,
        relightStrength: Float,
        lightAngleRad: Float
    ): Bitmap {
        ensureInitialized()
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val photoTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, uprightPhoto, 0)

        depthMap.rgbaBytes.rewind()
        val depthTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            depthMap.width, depthMap.height, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, depthMap.rgbaBytes
        )

        return try {
            renderToBitmap(uprightPhoto.width, uprightPhoto.height) {
                GLES30.glUseProgram(depth3dProgram)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(depth3dProgram, "uTexelSize"), 1f / uprightPhoto.width, 1f / uprightPhoto.height)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(depth3dProgram, "uFocusDepth"), focusDepth.coerceIn(0.05f, 0.95f))
                GLES30.glUniform1f(GLES30.glGetUniformLocation(depth3dProgram, "uApertureBlur"), apertureBlurPx.coerceIn(0f, 32f))
                GLES30.glUniform1i(GLES30.glGetUniformLocation(depth3dProgram, "uBokehMode"), bokehMode.id)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(depth3dProgram, "uRelightStrength"), relightStrength.coerceIn(0f, 1f))
                GLES30.glUniform1f(GLES30.glGetUniformLocation(depth3dProgram, "uLightAngleRad"), lightAngleRad)
                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, photoTex, depth3dProgram, "uPhotoTex")
                GlKit.bindTexture(1, GLES30.GL_TEXTURE_2D, depthTex, depth3dProgram, "uDepthTex")
                GlKit.drawQuad(quadBuffer)
            }
        } finally {
            GlKit.deleteTextures(photoTex, depthTex)
        }
    }

    private fun applyNpuResidualBlend(uprightSdr: Bitmap, res: NpuResidualMap, strength: Float): Bitmap {
        val photoTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, uprightSdr, 0)

        val resTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, resTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            res.width, res.height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, res.rgbaBytes
        )
        return try {
            renderToBitmap(uprightSdr.width, uprightSdr.height) {
                GLES30.glUseProgram(npuBlendProgram)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(npuBlendProgram, "uBlendStrength"), strength)
                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, photoTex, npuBlendProgram, "uPhotoTex")
                GlKit.bindTexture(1, GLES30.GL_TEXTURE_2D, resTex, npuBlendProgram, "uResidualTex")
                GlKit.drawQuad(quadBuffer)
            }
        } finally {
            GlKit.deleteTextures(photoTex, resTex)
        }
    }


    private fun renderUltraHdrGainMap(
        linearProTex: Int,
        localGainTex: Int,
        uprightSdr: Bitmap,
        logPacked: Boolean,
        globalGain: Float,
        rawZoom: Float,
        normRot: Int,
        gmW: Int,
        gmH: Int
    ): Bitmap {
        val sdrTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sdrTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, uprightSdr, 0)

        return try {
            renderToBitmap(gmW, gmH) {
                GLES30.glUseProgram(gainMapProgram)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(gainMapProgram, "uLogEncodedInput"), if (logPacked) 1 else 0)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(gainMapProgram, "uGlobalGain"), globalGain)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(gainMapProgram, "uRawZoom"), rawZoom.coerceAtLeast(1.0f))
                GLES30.glUniform1i(GLES30.glGetUniformLocation(gainMapProgram, "uRotateDeg"), normRot)

                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, linearProTex, gainMapProgram, "uLinearProTex")
                GlKit.bindTexture(1, GLES30.GL_TEXTURE_2D, localGainTex, gainMapProgram, "uLocalGainTex")
                GlKit.bindTexture(2, GLES30.GL_TEXTURE_2D, sdrTex, gainMapProgram, "uSdrPhotoTex")
                GlKit.drawQuad(quadBuffer)
            }
        } finally {
            GlKit.deleteTextures(sdrTex)
        }
    }

    private data class GuidedHdrResult(val globalGain: Float, val sigmaAnscombe: Float, val gainTexId: Int)

    private fun computeGuidedFilterHdr(
        linearTex: Int,
        logPacked: Boolean,
        userEv: Float,
        params: RawShaderParams,
        frameCount: Int,
        rawZoom: Float
    ): GuidedHdrResult {
        val meterTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, meterTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, METER_W, METER_H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, meterTex, 0)

        val rawBytes = ByteBuffer.allocateDirect(METER_W * METER_H * 4).order(ByteOrder.nativeOrder())
        try {
            GLES30.glViewport(0, 0, METER_W, METER_H)
            GLES30.glUseProgram(meterProgram)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(meterProgram, "uLogEncodedInput"), if (logPacked) 1 else 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(meterProgram, "uRawZoom"), rawZoom.coerceAtLeast(1.0f))
            GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, linearTex, meterProgram, "uLinearProTex")
            GlKit.drawQuad(quadBuffer)
            GLES30.glFinish()
            GLES30.glReadPixels(0, 0, METER_W, METER_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rawBytes)
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, fbos, 0)
            GlKit.deleteTextures(meterTex)
        }

        val gainBytes = ByteBuffer.allocateDirect(METER_W * METER_H * 4).order(ByteOrder.nativeOrder())
        val stats = if (HncsNativeCore.isLoaded) {
            HncsNativeCore.nativeComputeGuidedHdr(
                rawBytes, METER_W, METER_H, userEv, params.noiseS, params.noiseO, frameCount, gainBytes
            )
        } else null
        if (stats == null) {
            // Identity 0.0 EV gain fallback (3/7 * 255 = 109)
            for (i in 0 until METER_W * METER_H) { gainBytes.put(109); gainBytes.put(109); gainBytes.put(109); gainBytes.put(-1) }
        }
        gainBytes.rewind()

        val gainTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, gainTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, METER_W, METER_H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, gainBytes)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        return GuidedHdrResult(stats?.get(0) ?: 1.0f, stats?.get(1) ?: 0.015f, gainTex)
    }

    private fun createHdrFboTexture(w: Int, h: Int, useHalfFloat: Boolean): Int {
        val tex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        if (useHalfFloat) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        } else {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGB10_A2, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, null)
        }
        return tex
    }

    fun stylizeBitmap(
        source: Bitmap,
        profile: ActiveColorProfile,
        rotateDeg: Int,
        bokehMode: OpticalBokehMode,
        portraitEngine: NeuralPortraitEngine
    ): DevelopedPhotoResult {
        ensureInitialized()
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val styScale = (maxGlTextureSize.toFloat() / maxOf(source.width, source.height)).coerceAtMost(1f)
        val safeSrc = if (styScale < 0.99f) {
            Bitmap.createScaledBitmap(source, (source.width * styScale).toInt(), (source.height * styScale).toInt(), true)
        } else source

        val srcTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, safeSrc, 0)

        val hsvDayTex = profile.hsvLookDay.uploadToCurrentGlContext()
        val hsvTungTex = if (profile.hsvLookTung === profile.hsvLookDay) 0 else profile.hsvLookTung.uploadToCurrentGlContext()
        val curveTex = profile.dcpToneCurve?.uploadToCurrentGlContext() ?: 0
        val lutTex = profile.externalRgbLut?.uploadToCurrentGlContext() ?: 0

        var styled = try {
            renderToBitmap(safeSrc.width, safeSrc.height) {
                GLES30.glUseProgram(jpegProgram)
                uploadColorUniforms(jpegProgram, profile, 0.72f, curveTex, lutTex)

                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, srcTex, jpegProgram, "uPhotoTex")
                GlKit.bindTexture(1, GLES30.GL_TEXTURE_3D, hsvDayTex, jpegProgram, "uHsvLookDayTex")
                GlKit.bindTexture(2, GLES30.GL_TEXTURE_3D, if (hsvTungTex != 0) hsvTungTex else hsvDayTex, jpegProgram, "uHsvLookTungTex")
                GlKit.bindTexture(3, GLES30.GL_TEXTURE_2D, if (curveTex != 0) curveTex else dummy2dTex, jpegProgram, "uToneCurveTex")
                GlKit.bindTexture(4, GLES30.GL_TEXTURE_3D, if (lutTex != 0) lutTex else dummy3dTex, jpegProgram, "uCubeLutTex")
                GlKit.drawQuad(quadBuffer)
            }
        } finally {
            GlKit.deleteTextures(srcTex, hsvDayTex, hsvTungTex, curveTex, lutTex)
            if (safeSrc !== source) safeSrc.recycle()
        }

        // Rotate upright so Neural Portrait & Optical Bokeh also work on Front / UW / Logical Tele!
        val normRot = ((rotateDeg % 360) + 360) % 360
        if (normRot != 0) {
            val m = android.graphics.Matrix().apply { postRotate(normRot.toFloat()) }
            val rotated = Bitmap.createBitmap(styled, 0, 0, styled.width, styled.height, m, true)
            styled.recycle()
            styled = rotated
        }

        val depth3d = Depth3DEngine.estimateDepth(styled, portraitEngine, 0.5f, 0.5f)
        if (bokehMode != OpticalBokehMode.OFF || depth3d.hasNeuralSubject) {
            val blurRadius = if (bokehMode != OpticalBokehMode.OFF) 16.5f else 0f
            val relight = if (depth3d.hasNeuralSubject) 0.25f else 0.0f
            val refined = renderDepth3dBokehRelight(styled, depth3d, depth3d.focusDepth, blurRadius, bokehMode, relight, 0.65f)
            styled.recycle()
            styled = refined
        }
        return DevelopedPhotoResult(styled, alreadyRotatedUpright = true, hasUltraHdrGainmap = false, appliedNeuralPortrait = depth3d.hasNeuralSubject, depthMap = depth3d)
    }

    private fun uploadColorUniforms(program: Int, profile: ActiveColorProfile, dayWeight: Float, curveTex: Int, lutTex: Int) {
        GlKit.uploadSigmoidUniforms(program, profile.sigmoid)
        val tbl = profile.hsvLookDay
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uHsvDims"), tbl.satDivs.toFloat(), tbl.hueDivs.toFloat(), tbl.valDivs.toFloat())
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHsvSrgbEncoded"), if (tbl.srgbEncoded) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uIlluminantDayWeight"), dayWeight)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseHasselbladRgb"), if (profile.useHasselbladRgbSpace) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseDcpToneCurve"), if (curveTex != 0) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseExternalLut"), if (lutTex != 0) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutSize"), (profile.externalRgbLut?.size ?: 1).toFloat())
    }

    private fun renderToBitmap(w: Int, h: Int, draw: () -> Unit): Bitmap {
        val outTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)

        try {
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) error("FBO 未就绪 ($status)")
            GLES30.glViewport(0, 0, w, h)
            draw()
            GLES30.glFinish()

            val err = GLES30.glGetError()
            if (err != GLES30.GL_NO_ERROR) error("GPU 渲染错误 (0x${Integer.toHexString(err)})")

            val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            pixels.rewind()
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(pixels) }
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, fbos, 0)
            GlKit.deleteTextures(outTex)
        }
    }

    private fun uploadRawSnapshotTexture(snapshot: RawFrameSnapshot): Int {
        snapshot.bayerBuffer.rewind()
        val tex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI,
            snapshot.width, snapshot.height, 0,
            GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, snapshot.bayerBuffer
        )
        return tex
    }

    private fun uploadLensShadingMap(result: TotalCaptureResult): Int {
        val lsm = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) ?: return 0
        if (lsm.columnCount <= 0 || lsm.rowCount <= 0) return 0
        val gains = FloatArray(lsm.gainFactorCount).also { lsm.copyGainFactors(it, 0) }
        val buf = ByteBuffer.allocateDirect(gains.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(gains); position(0) }
        val tex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, lsm.columnCount, lsm.rowCount, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, buf)
        return tex
    }

    fun release() {
        if (!initialized) return
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (burstPrepProgram != 0) GLES30.glDeleteProgram(burstPrepProgram)
        if (hdrFloatPrepProgram != 0) GLES30.glDeleteProgram(hdrFloatPrepProgram)
        if (mfsrToProProgram != 0) GLES30.glDeleteProgram(mfsrToProProgram)
        if (rcdGreenProgram != 0) GLES30.glDeleteProgram(rcdGreenProgram)
        if (rcdChromaProgram != 0) GLES30.glDeleteProgram(rcdChromaProgram)
        if (meterProgram != 0) GLES30.glDeleteProgram(meterProgram)
        if (gradeProgram != 0) GLES30.glDeleteProgram(gradeProgram)
        if (gainMapProgram != 0) GLES30.glDeleteProgram(gainMapProgram)
        if (npuBlendProgram != 0) GLES30.glDeleteProgram(npuBlendProgram)
        if (mixedWbProxyProgram != 0) GLES30.glDeleteProgram(mixedWbProxyProgram)
        if (depth3dProgram != 0) GLES30.glDeleteProgram(depth3dProgram)
        if (psEnhanceProgram != 0) GLES30.glDeleteProgram(psEnhanceProgram)
        if (jpegProgram != 0) GLES30.glDeleteProgram(jpegProgram)
        GlKit.deleteTextures(dummy2dTex, dummy3dTex, dummyU16Tex)
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglTerminate(eglDisplay)
        initialized = false
    }
}
