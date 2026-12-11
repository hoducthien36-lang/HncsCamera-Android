package com.hncscam.app.gl

import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import com.hncscam.app.color.SigmoidParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay

object GlKit {

    const val EGL_RECORDABLE_ANDROID = 0x3142

    /**
     * Requests an OpenGL ES 3.0 EGLConfig with EGL_RECORDABLE_ANDROID enabled so
     * MediaRecorder's encoder Surface can share the viewfinder EGLContext directly.
     */
    class RecordableEglConfigChooser : GLSurfaceView.EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            val withRecordable = intArrayOf(
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                EGL_RECORDABLE_ANDROID, 1,
                EGL10.EGL_NONE
            )
            val fallback = intArrayOf(
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_RENDERABLE_TYPE, 0x0040,
                EGL10.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (egl.eglChooseConfig(display, withRecordable, configs, 1, num) && num[0] > 0 && configs[0] != null) {
                return configs[0]!!
            }
            if (egl.eglChooseConfig(display, fallback, configs, 1, num) && num[0] > 0 && configs[0] != null) {
                return configs[0]!!
            }
            error("Unable to find OpenGL ES 3.0 EGLConfig")
        }
    }

    fun chooseEgl14ConfigForContext(
        display: android.opengl.EGLDisplay,
        context: android.opengl.EGLContext
    ): android.opengl.EGLConfig {
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val num = IntArray(1)
        val cfgId = IntArray(1)
        if (EGL14.eglQueryContext(display, context, EGL14.EGL_CONFIG_ID, cfgId, 0) && cfgId[0] > 0) {
            val byId = intArrayOf(EGL14.EGL_CONFIG_ID, cfgId[0], EGL14.EGL_NONE)
            if (EGL14.eglChooseConfig(display, byId, 0, configs, 0, 1, num, 0) && num[0] > 0 && configs[0] != null) {
                return configs[0]!!
            }
        }
        val withRec = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        if (EGL14.eglChooseConfig(display, withRec, 0, configs, 0, 1, num, 0) && num[0] > 0 && configs[0] != null) {
            return configs[0]!!
        }
        val fallback = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        EGL14.eglChooseConfig(display, fallback, 0, configs, 0, 1, num, 0)
        return configs[0] ?: error("No EGL14 recordable config")
    }

    fun supportsHalfFloatFbo(): Boolean {
        val exts = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: return false
        return exts.contains("EXT_color_buffer_float") || exts.contains("EXT_color_buffer_half_float")
    }

    fun createQuadBuffer(): FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
            position(0)
        }

    fun drawQuad(quad: FloatBuffer) {
        quad.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw RuntimeException("GL Program link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw RuntimeException("GL Shader compile failed: $log")
        }
        return shader
    }

    fun createTexture(target: Int, filter: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES30.glBindTexture(target, id)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        if (target == GLES30.GL_TEXTURE_3D) {
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        }
        GLES30.glBindTexture(target, 0)
        return id
    }

    fun createOesTexture(): Int = createTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_LINEAR)

    fun createDummy2dTexture(): Int {
        val px = ByteBuffer.allocateDirect(4).apply { put(byteArrayOf(-1, -1, -1, -1)); position(0) }
        val id = createTexture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return id
    }

    fun createDummy3dTexture(): Int {
        val px = ByteBuffer.allocateDirect(4).apply { put(byteArrayOf(-1, -1, -1, -1)); position(0) }
        val id = createTexture(GLES30.GL_TEXTURE_3D, GLES30.GL_LINEAR)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, id)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, 1, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        return id
    }

    fun bindTexture(unit: Int, target: Int, texId: Int, program: Int, uniform: String) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(target, texId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, uniform), unit)
    }

    fun uploadSigmoidUniforms(program: Int, s: SigmoidParams) {
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(program, "uSigmoidParams"),
            s.middleGrey, s.filmFogA, s.filmPowerP, s.paperPowerQ
        )
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPreserveHue"), s.preserveHue)
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(program, "uInsetMat"), 1, false, s.insetColMajor, 0)
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(program, "uOutsetMat"), 1, false, s.outsetColMajor, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uEffects"), s.vignette, s.grain)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(program, "uShadowTint"), 1, s.shadowTintRgb, 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(program, "uHighlightTint"), 1, s.highlightTintRgb, 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uColorDrive"), s.vibrance, s.saturation, s.exposureGainMul)
    }

    fun deleteTextures(vararg ids: Int) {
        val valid = ids.filter { it != 0 }.toIntArray()
        if (valid.isNotEmpty()) GLES30.glDeleteTextures(valid.size, valid, 0)
    }
}
