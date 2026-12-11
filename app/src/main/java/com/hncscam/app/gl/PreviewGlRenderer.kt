package com.hncscam.app.gl

import android.graphics.SurfaceTexture
import android.opengl.*
import android.util.Size
import android.view.Surface
import com.hncscam.app.camera.GyroStabilizer
import com.hncscam.app.color.ActiveColorProfile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class PreviewGlRenderer(
    initialProfile: ActiveColorProfile,
    private val gyroStabilizer: GyroStabilizer,
    private val requestRenderCallback: () -> Unit,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    private var program = 0
    private var oesTexId = 0
    private var dummy2dTexId = 0
    private var dummy3dTexId = 0

    private var hsvDayTexId = 0
    private var hsvTungTexId = 0
    private var toneCurveTexId = 0
    private var cubeLutTexId = 0

    private var surfaceTexture: SurfaceTexture? = null
    private val quadBuffer = GlKit.createQuadBuffer()
    private val frameAvailable = AtomicBoolean(false)
    private val texMatrix = FloatArray(16)

    private val profileRef = AtomicReference(initialProfile)
    private val profileDirty = AtomicBoolean(true)

    @Volatile private var previewWidth = 1080
    @Volatile private var previewHeight = 1440
    @Volatile private var softwareGyroEisEnabled = false
    @Volatile private var liveIlluminantDayWeight = 0.65f
    @Volatile private var recordCinemaLog = false
    @Volatile private var nightPreviewBoost = 1.0f
    @Volatile private var focusPeakingEnabled = false

    private var viewWidth = 1080
    private var viewHeight = 1920

    private val recordLock = Any()
    private var pendingRecordSurface: Surface? = null
    private var pendingRecordWidth = 1080
    private var pendingRecordHeight = 1920
    private var recordStopRequested = false
    private var recordEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recordWidth = 1080
    private var recordHeight = 1920
    private var isRecordingGl = false

    fun setFocusPeakingEnabled(enabled: Boolean) {
        focusPeakingEnabled = enabled
        requestRenderCallback()
    }

    fun setNightPreviewBoost(boost: Float) {
        nightPreviewBoost = boost.coerceIn(1.0f, 3.0f)
        requestRenderCallback()
    }

    fun setSoftwareGyroEisEnabled(enabled: Boolean) {
        softwareGyroEisEnabled = enabled
        requestRenderCallback()
    }

    fun setLiveIlluminantDayWeight(dayWeight: Float) {
        // Exponential smoothing so indoor/outdoor LUT transitions are silky smooth
        liveIlluminantDayWeight += (dayWeight.coerceIn(0f, 1f) - liveIlluminantDayWeight) * 0.25f
    }

    fun setColorProfile(profile: ActiveColorProfile) {
        profileRef.set(profile)
        profileDirty.set(true)
        requestRenderCallback()
    }

    fun setCameraPreviewSize(size: Size, sensorOrientation: Int) {
        val swap = sensorOrientation == 90 || sensorOrientation == 270
        previewWidth = if (swap) size.height else size.width
        previewHeight = if (swap) size.width else size.height
    }

    fun startVideoSurface(surface: Surface, width: Int, height: Int, cinemaLogOutput: Boolean) {
        recordCinemaLog = cinemaLogOutput
        synchronized(recordLock) {
            pendingRecordSurface = surface
            pendingRecordWidth = width
            pendingRecordHeight = height
            recordStopRequested = false
        }
        requestRenderCallback()
    }

    fun stopVideoSurface() {
        recordCinemaLog = false
        synchronized(recordLock) {
            pendingRecordSurface = null
            recordStopRequested = true
        }
        requestRenderCallback()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.04f, 0.04f, 0.05f, 1f)
        program = GlKit.buildProgram(GlShaders.PREVIEW_VERTEX_SHADER, GlShaders.PREVIEW_FRAGMENT_SHADER)
        oesTexId = GlKit.createOesTexture()
        dummy2dTexId = GlKit.createDummy2dTexture()
        dummy3dTexId = GlKit.createDummy3dTexture()
        hsvDayTexId = 0; hsvTungTexId = 0; toneCurveTexId = 0; cubeLutTexId = 0
        profileDirty.set(true)
        Matrix.setIdentityM(texMatrix, 0)

        surfaceTexture?.release()
        surfaceTexture = SurfaceTexture(oesTexId).apply {
            setOnFrameAvailableListener {
                frameAvailable.set(true)
                requestRenderCallback()
            }
        }
        onSurfaceTextureReady(surfaceTexture!!)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        val hasNewFrame = frameAvailable.compareAndSet(true, false)
        if (hasNewFrame) {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        }

        val profile = profileRef.get()
        if (profileDirty.compareAndSet(true, false)) {
            GlKit.deleteTextures(hsvDayTexId, hsvTungTexId, toneCurveTexId, cubeLutTexId)
            hsvDayTexId = profile.hsvLookDay.uploadToCurrentGlContext()
            hsvTungTexId = if (profile.hsvLookTung === profile.hsvLookDay) 0 else profile.hsvLookTung.uploadToCurrentGlContext()
            toneCurveTexId = profile.dcpToneCurve?.uploadToCurrentGlContext() ?: 0
            cubeLutTexId = profile.externalRgbLut?.uploadToCurrentGlContext() ?: 0
        }

        // 1. Viewfinder ALWAYS displays the rich graded Hasselblad/Leica look (even while recording Cinema Log!)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        drawGradedFrame(profile, viewWidth, viewHeight, outputCinemaLog = false)

        // 2. Encoder Surface draws either Graded 4K OR Dual-Path Flat Cinema Log!
        handleVideoRecordingFrame(profile, st, hasNewFrame)
    }

    private fun drawGradedFrame(profile: ActiveColorProfile, targetW: Int, targetH: Int, outputCinemaLog: Boolean) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)

        val viewAspect = targetW.toFloat() / targetH.toFloat()
        val camAspect = previewWidth.toFloat() / previewHeight.toFloat()
        val cropX = if (camAspect > viewAspect) viewAspect / camAspect else 1f
        val cropY = if (camAspect < viewAspect) camAspect / viewAspect else 1f

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCropScale"), cropX, cropY)
        if (softwareGyroEisEnabled) {
            GLES30.glUniform4f(
                GLES30.glGetUniformLocation(program, "uGyroEis"),
                gyroStabilizer.eisShiftX, gyroStabilizer.eisShiftY, gyroStabilizer.eisRollRad, 0.89f
            )
        } else {
            GLES30.glUniform4f(GLES30.glGetUniformLocation(program, "uGyroEis"), 0f, 0f, 0f, 1.0f)
        }

        GlKit.uploadSigmoidUniforms(program, profile.sigmoid)
        val tbl = profile.hsvLookDay
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uHsvDims"), tbl.satDivs.toFloat(), tbl.hueDivs.toFloat(), tbl.valDivs.toFloat())
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHsvSrgbEncoded"), if (tbl.srgbEncoded) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uIlluminantDayWeight"), liveIlluminantDayWeight)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseHasselbladRgb"), if (profile.useHasselbladRgbSpace) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseDcpToneCurve"), if (toneCurveTexId != 0) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseExternalLut"), if (cubeLutTexId != 0) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutSize"), (profile.externalRgbLut?.size ?: 1).toFloat())
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uOutputCinemaLog"), if (outputCinemaLog) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uNightPreviewBoost"), nightPreviewBoost)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uFocusPeaking"), if (focusPeakingEnabled && !outputCinemaLog) 1f else 0f)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uPreviewTexel"), 1f / previewWidth.coerceAtLeast(1), 1f / previewHeight.coerceAtLeast(1))

        val dayTex = if (hsvDayTexId != 0) hsvDayTexId else dummy3dTexId
        val tungTex = if (hsvTungTexId != 0) hsvTungTexId else dayTex

        GlKit.bindTexture(0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId, program, "uCameraTex")
        GlKit.bindTexture(1, GLES30.GL_TEXTURE_3D, dayTex, program, "uHsvLookDayTex")
        GlKit.bindTexture(2, GLES30.GL_TEXTURE_3D, tungTex, program, "uHsvLookTungTex")
        GlKit.bindTexture(3, GLES30.GL_TEXTURE_2D, if (toneCurveTexId != 0) toneCurveTexId else dummy2dTexId, program, "uToneCurveTex")
        GlKit.bindTexture(4, GLES30.GL_TEXTURE_3D, if (cubeLutTexId != 0) cubeLutTexId else dummy3dTexId, program, "uCubeLutTex")

        GlKit.drawQuad(quadBuffer)
    }

    private fun handleVideoRecordingFrame(profile: ActiveColorProfile, st: SurfaceTexture, hasNewFrame: Boolean) {
        val display = EGL14.eglGetCurrentDisplay()
        val context = EGL14.eglGetCurrentContext()
        val viewDrawSurf = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val viewReadSurf = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)

        var newSurf: Surface? = null
        var stopNow = false
        synchronized(recordLock) {
            if (recordStopRequested) {
                stopNow = true; recordStopRequested = false
            } else if (pendingRecordSurface != null) {
                newSurf = pendingRecordSurface
                recordWidth = pendingRecordWidth; recordHeight = pendingRecordHeight
                pendingRecordSurface = null
            }
        }

        if (stopNow) { destroyRecordEglSurface(display); return }

        if (newSurf != null) {
            destroyRecordEglSurface(display)
            try {
                val cfg = GlKit.chooseEgl14ConfigForContext(display, context)
                recordEglSurface = EGL14.eglCreateWindowSurface(display, cfg, newSurf, intArrayOf(EGL14.EGL_NONE), 0)
                isRecordingGl = (recordEglSurface != EGL14.EGL_NO_SURFACE)
            } catch (_: Exception) {
                isRecordingGl = false
            }
        }

        if (isRecordingGl && hasNewFrame && recordEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(display, recordEglSurface, recordEglSurface, context)) {
                GLES30.glViewport(0, 0, recordWidth, recordHeight)
                drawGradedFrame(profile, recordWidth, recordHeight, outputCinemaLog = recordCinemaLog)
                EGLExt.eglPresentationTimeANDROID(display, recordEglSurface, st.timestamp)
                EGL14.eglSwapBuffers(display, recordEglSurface)
                EGL14.eglMakeCurrent(display, viewDrawSurf, viewReadSurf, context)
            }
        }
    }

    private fun destroyRecordEglSurface(display: EGLDisplay) {
        if (recordEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, recordEglSurface)
            recordEglSurface = EGL14.EGL_NO_SURFACE
        }
        isRecordingGl = false
    }

    fun release() {
        surfaceTexture?.release()
        surfaceTexture = null
    }
}
