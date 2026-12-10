package com.hncscam.app.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Size
import com.hncscam.app.color.ColorStyle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class PreviewGlRenderer(
    private val requestRenderCallback: () -> Unit,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    private var program = 0
    private var oesTexId = 0
    private var lutTexId = 0
    private var lutSize = 0
    private var surfaceTexture: SurfaceTexture? = null

    private val frameAvailable = AtomicBoolean(false)
    private val texMatrix = FloatArray(16)

    @Volatile
    private var activeStyle: ColorStyle = ColorStyle.HASSELBLAD_HNCS

    private val pendingLut = AtomicReference<CubeLutData?>(null)
    private val lutDirty = AtomicBoolean(false)

    private var viewWidth = 1080
    private var viewHeight = 1920
    @Volatile
    private var previewWidth = 1920
    @Volatile
    private var previewHeight = 1080

    private val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            // x, y, u, v
            put(floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            ))
            position(0)
        }

    fun setStyle(style: ColorStyle) {
        activeStyle = style
        requestRenderCallback()
    }

    fun setExternalLut(lut: CubeLutData?) {
        pendingLut.set(lut)
        lutDirty.set(true)
        requestRenderCallback()
    }

    fun setCameraPreviewSize(size: Size) {
        // Camera rear sensor is landscape; portrait view swaps width/height
        previewWidth = size.height
        previewHeight = size.width
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.04f, 0.04f, 0.05f, 1f)
        program = GlShaders.buildProgram(
            GlShaders.PREVIEW_VERTEX_SHADER,
            GlShaders.PREVIEW_FRAGMENT_SHADER
        )

        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        oesTexId = texIds[0]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        Matrix.setIdentityM(texMatrix, 0)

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

        if (lutDirty.compareAndSet(true, false)) {
            if (lutTexId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(lutTexId), 0)
                lutTexId = 0
                lutSize = 0
            }
            val nextLut = pendingLut.get()
            if (nextLut != null) {
                lutTexId = nextLut.uploadToCurrentGlContext()
                lutSize = nextLut.size
            }
        }

        GLES30.glUseProgram(program)

        // Compute center-crop scale so viewfinder fills screen without stretching
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val camAspect = previewWidth.toFloat() / previewHeight.toFloat()
        val cropX = if (camAspect > viewAspect) viewAspect / camAspect else 1f
        val cropY = if (camAspect < viewAspect) camAspect / viewAspect else 1f

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCropScale"), cropX, cropY)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uBrandStyle"), activeStyle.id)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseExternalLut"), if (lutTexId != 0) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutSize"), lutSize.toFloat().coerceAtLeast(1f))

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCameraTex"), 0)

        if (lutTexId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLutTex"), 1)
        }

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

    fun release() {
        surfaceTexture?.release()
        surfaceTexture = null
    }
}
