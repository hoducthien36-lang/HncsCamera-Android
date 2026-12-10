package com.hncscam.app.gl

import android.graphics.Bitmap
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.LensShadingMap
import android.media.Image
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import com.hncscam.app.color.ColorStyle
import com.hncscam.app.color.RawShaderParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Offscreen OpenGL ES 3.0 GPU developer.
 * Route B: Develops 10/12/14-bit RAW_SENSOR directly on GPU (Lens Shading + 5x5 Demosaic
 * + White Balance + Sensor->sRGB Matrix + Linear HNCS/Brand Color Science + optional 3D LUT).
 * Also supports fallback JPEG GPU stylization for phones without Camera2 RAW capability.
 */
class OffscreenGpuDeveloper {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var rawProgram = 0
    private var jpegProgram = 0
    private var initialized = false

    // Flip-free quad: FBO bottom-left (-1,-1) reads texture top-left (0,0),
    // so glReadPixels row 0 corresponds directly to Bitmap top row 0.
    private val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            ))
            position(0)
        }

    private fun ensureInitialized() {
        if (initialized) return

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        val config = configs[0] ?: throw RuntimeException("Unable to choose EGL3 config")

        val ctxAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val surfAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 16,
            EGL14.EGL_HEIGHT, 16,
            EGL14.EGL_NONE
        )
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, surfAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        rawProgram = GlShaders.buildProgram(
            GlShaders.FULLSCREEN_VERTEX_SHADER,
            GlShaders.RAW_DEVELOP_FRAGMENT_SHADER
        )
        jpegProgram = GlShaders.buildProgram(
            GlShaders.FULLSCREEN_VERTEX_SHADER,
            GlShaders.JPEG_STYLIZE_FRAGMENT_SHADER
        )
        initialized = true
    }

    fun developRaw(
        rawImage: Image,
        params: RawShaderParams,
        result: TotalCaptureResult,
        style: ColorStyle,
        lut: CubeLutData?
    ): Bitmap {
        ensureInitialized()
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val width = rawImage.width
        val height = rawImage.height
        val plane = rawImage.planes[0]
        val rawBuf = plane.buffer
        rawBuf.rewind()

        // 1. Upload 16-bit Bayer RAW texture (GL_R16UI must use GL_NEAREST)
        val rawTex = genTexture2d(GLES30.GL_NEAREST)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, plane.rowStride / 2)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI,
            width, height, 0,
            GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, rawBuf
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)

        // 2. Upload optional Lens Shading Map (removes purple/green vignette on RAW)
        val lsm: LensShadingMap? = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        var lsmTex = 0
        if (lsm != null && lsm.columnCount > 0 && lsm.rowCount > 0) {
            val gains = FloatArray(lsm.gainFactorCount)
            lsm.copyGainFactors(gains, 0)
            val lsmBuf = ByteBuffer.allocateDirect(gains.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(gains)
                    position(0)
                }
            lsmTex = genTexture2d(GLES30.GL_LINEAR)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lsmTex)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
                lsm.columnCount, lsm.rowCount, 0,
                GLES30.GL_RGBA, GLES30.GL_FLOAT, lsmBuf
            )
        }

        // 3. Upload optional 3D LUT
        val lutTex = lut?.uploadToCurrentGlContext() ?: 0

        // 4. Create offscreen FBO at full sensor resolution
        val outTex = genTexture2d(GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            width, height, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, outTex, 0
        )

        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(rawProgram)

        GLES30.glUniform2i(GLES30.glGetUniformLocation(rawProgram, "uRawSize"), width, height)
        GLES30.glUniform4fv(GLES30.glGetUniformLocation(rawProgram, "uBlackLevel"), 1, params.blackLevel, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(rawProgram, "uWhiteLevel"), params.whiteLevel)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uCfaPattern"), params.cfaPattern)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(rawProgram, "uWbGains"), 1, params.wbGains, 0)
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(rawProgram, "uCamToLinearSrgb"), 1, false, params.camToLinearSrgb, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uBrandStyle"), style.id)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uHasLensShading"), if (lsmTex != 0) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uUseExternalLut"), if (lutTex != 0) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(rawProgram, "uLutSize"), (lut?.size ?: 1).toFloat())

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uRawTex"), 0)

        if (lsmTex != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lsmTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uLensShadingTex"), 1)
        }
        if (lutTex != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(rawProgram, "uLutTex"), 2)
        }

        drawFullQuad()
        GLES30.glFinish()

        val pixelBuf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixelBuf)
        pixelBuf.rewind()

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(pixelBuf)

        // Cleanup GPU allocations
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(rawTex), 0)
        GLES30.glDeleteTextures(1, intArrayOf(outTex), 0)
        if (lsmTex != 0) GLES30.glDeleteTextures(1, intArrayOf(lsmTex), 0)
        if (lutTex != 0) GLES30.glDeleteTextures(1, intArrayOf(lutTex), 0)

        return bitmap
    }

    fun stylizeBitmap(source: Bitmap, style: ColorStyle, lut: CubeLutData?): Bitmap {
        ensureInitialized()
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val width = source.width
        val height = source.height

        val srcTex = genTexture2d(GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, source, 0)

        val lutTex = lut?.uploadToCurrentGlContext() ?: 0

        val outTex = genTexture2d(GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            width, height, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, outTex, 0
        )

        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(jpegProgram)

        GLES30.glUniform1i(GLES30.glGetUniformLocation(jpegProgram, "uBrandStyle"), style.id)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(jpegProgram, "uUseExternalLut"), if (lutTex != 0) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(jpegProgram, "uLutSize"), (lut?.size ?: 1).toFloat())

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(jpegProgram, "uPhotoTex"), 0)

        if (lutTex != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(jpegProgram, "uLutTex"), 1)
        }

        drawFullQuad()
        GLES30.glFinish()

        val pixelBuf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixelBuf)
        pixelBuf.rewind()

        val outBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        outBitmap.copyPixelsFromBuffer(pixelBuf)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(srcTex), 0)
        GLES30.glDeleteTextures(1, intArrayOf(outTex), 0)
        if (lutTex != 0) GLES30.glDeleteTextures(1, intArrayOf(lutTex), 0)

        return outBitmap
    }

    private fun drawFullQuad() {
        quadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun genTexture2d(filter: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    fun release() {
        if (!initialized) return
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (rawProgram != 0) GLES30.glDeleteProgram(rawProgram)
        if (jpegProgram != 0) GLES30.glDeleteProgram(jpegProgram)
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglTerminate(eglDisplay)
        initialized = false
    }
}
