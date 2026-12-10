package com.hncscam.app.gl

import android.graphics.Bitmap
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.opengl.*
import com.hncscam.app.color.ActiveColorProfile
import com.hncscam.app.color.RawShaderParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

class OffscreenGpuDeveloper {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var rawProgram = 0
    private var jpegProgram = 0
    private var dummy2dTex = 0
    private var dummy3dTex = 0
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

        rawProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.RAW_DEVELOP_FRAGMENT_SHADER)
        jpegProgram = GlKit.buildProgram(GlShaders.FULLSCREEN_VERTEX_SHADER, GlShaders.JPEG_STYLIZE_FRAGMENT_SHADER)
        dummy2dTex = GlKit.createDummy2dTexture()
        dummy3dTex = GlKit.createDummy3dTexture()
        initialized = true
    }

    fun developRaw(
        rawImage: Image,
        params: RawShaderParams,
        result: TotalCaptureResult,
        profile: ActiveColorProfile
    ): Bitmap {
        ensureInitialized()
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val w = rawImage.width
        val h = rawImage.height
        val rawTex = uploadRawTexture(rawImage, w, h)
        val lsmTex = uploadLensShadingMap(result)
        val hsvTex = profile.hsvLookTable.uploadToCurrentGlContext()
        val curveTex = profile.dcpToneCurve?.uploadToCurrentGlContext() ?: 0
        val lutTex = profile.externalRgbLut?.uploadToCurrentGlContext() ?: 0

        return try {
            renderToBitmap(w, h) {
                GLES30.glUseProgram(rawProgram)
                GLES30.glUniform2i(GLES30.glGetUniformLocation(rawProgram, "uRawSize"), w, h)
                GLES30.glUniform4fv(GLES30.glGetUniformLocation(rawProgram, "uBlackLevel"), 1, params.blackLevel, 0)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(rawProgram, "uWhiteLevel"), params.whiteLevel)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uCfaPattern"), params.cfaPattern)
                GLES30.glUniform3fv(GLES30.glGetUniformLocation(rawProgram, "uWbGains"), 1, params.wbGains, 0)
                val totalGain = params.exposureGain * 2.0.pow(profile.dcpExposureOffsetEv.toDouble()).toFloat()
                GLES30.glUniform1f(GLES30.glGetUniformLocation(rawProgram, "uExposureGain"), totalGain)
                GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(rawProgram, "uCamToProPhoto"), 1, false, params.camToProPhotoColMajor, 0)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uHasLensShading"), if (lsmTex != 0) 1 else 0)

                uploadColorUniforms(rawProgram, profile, curveTex, lutTex)

                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, rawTex, rawProgram, "uRawTex")
                GlKit.bindTexture(1, GLES30.GL_TEXTURE_2D, if (lsmTex != 0) lsmTex else dummy2dTex, rawProgram, "uLensShadingTex")
                GlKit.bindTexture(2, GLES30.GL_TEXTURE_3D, hsvTex, rawProgram, "uHsvLookTex")
                GlKit.bindTexture(3, GLES30.GL_TEXTURE_2D, if (curveTex != 0) curveTex else dummy2dTex, rawProgram, "uToneCurveTex")
                GlKit.bindTexture(4, GLES30.GL_TEXTURE_3D, if (lutTex != 0) lutTex else dummy3dTex, rawProgram, "uCubeLutTex")

                GlKit.drawQuad(quadBuffer)
            }
        } finally {
            GlKit.deleteTextures(rawTex, lsmTex, hsvTex, curveTex, lutTex)
        }
    }

    fun stylizeBitmap(source: Bitmap, profile: ActiveColorProfile): Bitmap {
        ensureInitialized()
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val srcTex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, source, 0)

        val hsvTex = profile.hsvLookTable.uploadToCurrentGlContext()
        val curveTex = profile.dcpToneCurve?.uploadToCurrentGlContext() ?: 0
        val lutTex = profile.externalRgbLut?.uploadToCurrentGlContext() ?: 0

        return try {
            renderToBitmap(source.width, source.height) {
                GLES30.glUseProgram(jpegProgram)
                uploadColorUniforms(jpegProgram, profile, curveTex, lutTex)

                GlKit.bindTexture(0, GLES30.GL_TEXTURE_2D, srcTex, jpegProgram, "uPhotoTex")
                GlKit.bindTexture(1, GLES30.GL_TEXTURE_3D, hsvTex, jpegProgram, "uHsvLookTex")
                GlKit.bindTexture(2, GLES30.GL_TEXTURE_2D, if (curveTex != 0) curveTex else dummy2dTex, jpegProgram, "uToneCurveTex")
                GlKit.bindTexture(3, GLES30.GL_TEXTURE_3D, if (lutTex != 0) lutTex else dummy3dTex, jpegProgram, "uCubeLutTex")

                GlKit.drawQuad(quadBuffer)
            }
        } finally {
            GlKit.deleteTextures(srcTex, hsvTex, curveTex, lutTex)
        }
    }

    private fun uploadColorUniforms(program: Int, profile: ActiveColorProfile, curveTex: Int, lutTex: Int) {
        GlKit.uploadSigmoidUniforms(program, profile.sigmoid)
        val tbl = profile.hsvLookTable
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uHsvDims"), tbl.satDivs.toFloat(), tbl.hueDivs.toFloat(), tbl.valDivs.toFloat())
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHsvSrgbEncoded"), if (tbl.srgbEncoded) 1 else 0)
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

    private fun uploadRawTexture(rawImage: Image, w: Int, h: Int): Int {
        val plane = rawImage.planes[0]
        val src = plane.buffer.apply { rewind() }
        val rowBytes = w * 2
        val packed = if (plane.rowStride == rowBytes) src else {
            ByteBuffer.allocateDirect(rowBytes * h).order(ByteOrder.nativeOrder()).also { dst ->
                val row = ByteArray(rowBytes)
                for (y in 0 until h) {
                    src.position(y * plane.rowStride)
                    src.get(row, 0, rowBytes)
                    dst.put(row)
                }
                dst.position(0)
            }
        }
        val tex = GlKit.createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI, w, h, 0, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, packed)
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
        if (rawProgram != 0) GLES30.glDeleteProgram(rawProgram)
        if (jpegProgram != 0) GLES30.glDeleteProgram(jpegProgram)
        GlKit.deleteTextures(dummy2dTex, dummy3dTex)
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglTerminate(eglDisplay)
        initialized = false
    }
}
