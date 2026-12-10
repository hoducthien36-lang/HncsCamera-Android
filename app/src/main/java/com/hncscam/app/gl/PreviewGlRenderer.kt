package com.hncscam.app.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Size
import com.hncscam.app.color.ActiveColorProfile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class PreviewGlRenderer(
    initialProfile: ActiveColorProfile,
    private val requestRenderCallback: () -> Unit,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    private var program = 0
    private var oesTexId = 0
    private var dummy2dTexId = 0
    private var dummy3dTexId = 0

    private var hsvLookTexId = 0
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
    private var viewWidth = 1080
    private var viewHeight = 1920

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

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.04f, 0.04f, 0.05f, 1f)
        program = GlKit.buildProgram(GlShaders.PREVIEW_VERTEX_SHADER, GlShaders.PREVIEW_FRAGMENT_SHADER)
        oesTexId = GlKit.createOesTexture()
        dummy2dTexId = GlKit.createDummy2dTexture()
        dummy3dTexId = GlKit.createDummy3dTexture()
        hsvLookTexId = 0; toneCurveTexId = 0; cubeLutTexId = 0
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
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val st = surfaceTexture ?: return
        if (frameAvailable.compareAndSet(true, false)) {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        }

        val profile = profileRef.get()
        if (profileDirty.compareAndSet(true, false)) {
            GlKit.deleteTextures(hsvLookTexId, toneCurveTexId, cubeLutTexId)
            hsvLookTexId = profile.hsvLookTable.uploadToCurrentGlContext()
            toneCurveTexId = profile.dcpToneCurve?.uploadToCurrentGlContext() ?: 0
            cubeLutTexId = profile.externalRgbLut?.uploadToCurrentGlContext() ?: 0
        }

        GLES30.glUseProgram(program)
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val camAspect = previewWidth.toFloat() / previewHeight.toFloat()
        val cropX = if (camAspect > viewAspect) viewAspect / camAspect else 1f
        val cropY = if (camAspect < viewAspect) camAspect / viewAspect else 1f

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCropScale"), cropX, cropY)

        GlKit.uploadSigmoidUniforms(program, profile.sigmoid)
        val tbl = profile.hsvLookTable
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uHsvDims"), tbl.satDivs.toFloat(), tbl.hueDivs.toFloat(), tbl.valDivs.toFloat())
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHsvSrgbEncoded"), if (tbl.srgbEncoded) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseDcpToneCurve"), if (toneCurveTexId != 0) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseExternalLut"), if (cubeLutTexId != 0) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutSize"), (profile.externalRgbLut?.size ?: 1).toFloat())

        GlKit.bindTexture(0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId, program, "uCameraTex")
        GlKit.bindTexture(1, GLES30.GL_TEXTURE_3D, if (hsvLookTexId != 0) hsvLookTexId else dummy3dTexId, program, "uHsvLookTex")
        GlKit.bindTexture(2, GLES30.GL_TEXTURE_2D, if (toneCurveTexId != 0) toneCurveTexId else dummy2dTexId, program, "uToneCurveTex")
        GlKit.bindTexture(3, GLES30.GL_TEXTURE_3D, if (cubeLutTexId != 0) cubeLutTexId else dummy3dTexId, program, "uCubeLutTex")

        GlKit.drawQuad(quadBuffer)
    }

    fun release() {
        surfaceTexture?.release()
        surfaceTexture = null
    }
}
