package com.hncscam.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.OrientationEventListener
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hncscam.app.camera.CameraLensInfo
import com.hncscam.app.camera.DualCameraController
import com.hncscam.app.camera.RawCaptureBundle
import com.hncscam.app.color.ColorStyle
import com.hncscam.app.color.SensorColorMath
import com.hncscam.app.gl.CubeLutData
import com.hncscam.app.gl.OffscreenGpuDeveloper
import com.hncscam.app.gl.PreviewGlRenderer
import com.hncscam.app.storage.PhotoStorage
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var glViewfinder: GLSurfaceView
    private lateinit var shutterFlash: View
    private lateinit var tvPipelineBadge: TextView
    private lateinit var btnToggleDng: TextView
    private lateinit var btnImportLut: TextView
    private lateinit var btnSwitchLens: TextView
    private lateinit var tvStatusHint: TextView
    private lateinit var tvEvLabel: TextView
    private lateinit var seekEv: SeekBar
    private lateinit var stylePillContainer: LinearLayout
    private lateinit var btnShutter: View
    private lateinit var btnClearLut: TextView
    private lateinit var tvBusyIndicator: TextView

    private lateinit var previewRenderer: PreviewGlRenderer
    private lateinit var cameraController: DualCameraController
    private val gpuDeveloper = OffscreenGpuDeveloper()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var developThread: HandlerThread? = null
    private var developHandler: Handler? = null

    private var surfaceTexture: SurfaceTexture? = null
    private var rearLenses: List<CameraLensInfo> = emptyList()
    private var currentLensIndex = 0

    @Volatile
    private var activeStyle: ColorStyle = ColorStyle.HASSELBLAD_HNCS
    @Volatile
    private var activeLut: CubeLutData? = null
    @Volatile
    private var saveDngEnabled = false
    @Volatile
    private var deviceOrientationDeg = 0

    private val isCapturing = AtomicBoolean(false)
    private var orientationListener: OrientationEventListener? = null
    private val styleButtons = mutableListOf<TextView>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true) {
            tryOpenActiveLens()
        } else {
            Toast.makeText(this, "需要相机权限才能取景和拍照", Toast.LENGTH_LONG).show()
        }
    }

    private val lutPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val stream = contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法读取所选文件")
            val parsed = CubeLutData.parse("自定义LUT", stream)
            activeLut = parsed
            previewRenderer.setExternalLut(parsed)
            btnClearLut.visibility = View.VISIBLE
            updateStatusHint()
            Toast.makeText(this, "已加载 ${parsed.size}³ 3D LUT", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "LUT 加载失败: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupThreads()
        setupCameraController()
        setupViewfinder()
        setupControls()
        setupOrientationListener()
    }

    private fun bindViews() {
        glViewfinder = findViewById(R.id.glViewfinder)
        shutterFlash = findViewById(R.id.shutterFlash)
        tvPipelineBadge = findViewById(R.id.tvPipelineBadge)
        btnToggleDng = findViewById(R.id.btnToggleDng)
        btnImportLut = findViewById(R.id.btnImportLut)
        btnSwitchLens = findViewById(R.id.btnSwitchLens)
        tvStatusHint = findViewById(R.id.tvStatusHint)
        tvEvLabel = findViewById(R.id.tvEvLabel)
        seekEv = findViewById(R.id.seekEv)
        stylePillContainer = findViewById(R.id.stylePillContainer)
        btnShutter = findViewById(R.id.btnShutter)
        btnClearLut = findViewById(R.id.btnClearLut)
        tvBusyIndicator = findViewById(R.id.tvBusyIndicator)
    }

    private fun setupThreads() {
        cameraThread = HandlerThread("CameraThread").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)
        developThread = HandlerThread("RawDevelopThread").apply { start() }
        developHandler = Handler(developThread!!.looper)
    }

    private fun setupCameraController() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cameraController = DualCameraController(
            cameraManager = manager,
            backgroundHandler = cameraHandler!!,
            onCameraOpened = { lens, previewSize ->
                previewRenderer.setCameraPreviewSize(previewSize)
                runOnUiThread {
                    val modeText = if (lens.supportsRaw) "12-bit RAW 显影" else "标准模式"
                    tvPipelineBadge.text = "$modeText · ${String.format(Locale.US, "%.1f", lens.focalLengthMm)}mm"
                    btnToggleDng.visibility = if (lens.supportsRaw) View.VISIBLE else View.GONE
                }
            },
            onRawReady = { bundle -> handleRawBundle(bundle) },
            onJpegFallbackReady = { bytes, sensorOrient -> handleJpegFallback(bytes, sensorOrient) },
            onError = { msg ->
                isCapturing.set(false)
                runOnUiThread {
                    tvBusyIndicator.visibility = View.GONE
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        )
        rearLenses = cameraController.listRearLenses()
        btnSwitchLens.visibility = if (rearLenses.size > 1) View.VISIBLE else View.GONE
    }

    private fun setupViewfinder() {
        glViewfinder.setEGLContextClientVersion(3)
        glViewfinder.preserveEGLContextOnPause = true
        previewRenderer = PreviewGlRenderer(
            requestRenderCallback = { glViewfinder.requestRender() },
            onSurfaceTextureReady = { st ->
                surfaceTexture = st
                runOnUiThread { checkPermissionsAndStart() }
            }
        )
        glViewfinder.setRenderer(previewRenderer)
        glViewfinder.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    private fun setupControls() {
        // Build 5 brand color style pills
        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val padV = (8 * density).toInt()
        val marginEnd = (10 * density).toInt()

        ColorStyle.entries.forEach { style ->
            val pill = TextView(this).apply {
                text = style.displayName
                textSize = 13f
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, marginEnd, 0) }
                setOnClickListener {
                    activeStyle = style
                    previewRenderer.setStyle(style)
                    refreshStylePills()
                    updateStatusHint()
                }
            }
            styleButtons.add(pill)
            stylePillContainer.addView(pill)
        }
        refreshStylePills()
        updateStatusHint()

        // EV slider: 0..12 maps to -2.0 .. +2.0 EV in ~0.33 steps (default index 5 -> -0.3 EV)
        seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val ev = (progress - 6) / 3.0f
                tvEvLabel.text = String.format(Locale.US, "EV %+.1f", ev)
                cameraController.updateExposureEv(ev)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnToggleDng.setOnClickListener {
            saveDngEnabled = !saveDngEnabled
            btnToggleDng.text = if (saveDngEnabled) "存DNG: 开" else "存DNG: 关"
            btnToggleDng.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (saveDngEnabled) R.color.accent_hasselblad else R.color.text_secondary
                )
            )
        }

        btnImportLut.setOnClickListener {
            lutPickerLauncher.launch(arrayOf("*/*"))
        }

        btnClearLut.setOnClickListener {
            activeLut = null
            previewRenderer.setExternalLut(null)
            btnClearLut.visibility = View.GONE
            updateStatusHint()
        }

        btnSwitchLens.setOnClickListener {
            if (rearLenses.size > 1) {
                currentLensIndex = (currentLensIndex + 1) % rearLenses.size
                tryOpenActiveLens()
            }
        }

        btnShutter.setOnClickListener {
            if (!isCapturing.compareAndSet(false, true)) return@setOnClickListener
            triggerShutterFlash()
            tvBusyIndicator.visibility = View.VISIBLE
            cameraController.capturePhoto()
        }
    }

    private fun refreshStylePills() {
        ColorStyle.entries.forEachIndexed { idx, style ->
            val selected = (style == activeStyle)
            styleButtons[idx].setBackgroundResource(
                if (selected) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive
            )
            styleButtons[idx].setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.text_primary else R.color.text_secondary
                )
            )
        }
    }

    private fun updateStatusHint() {
        val lutSuffix = activeLut?.let { " + 外部${it.size}³ LUT" } ?: ""
        tvStatusHint.text = activeStyle.subtitle + lutSuffix
    }

    private fun triggerShutterFlash() {
        shutterFlash.alpha = 0.65f
        shutterFlash.animate().alpha(0f).setDuration(180).start()
    }

    private fun setupOrientationListener() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                deviceOrientationDeg = ((orientation + 45) / 90 * 90) % 360
            }
        }
    }

    private fun checkPermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            tryOpenActiveLens()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun tryOpenActiveLens() {
        val st = surfaceTexture ?: return
        if (rearLenses.isEmpty()) {
            Toast.makeText(this, "未检测到可用的后置摄像头", Toast.LENGTH_LONG).show()
            return
        }
        val lens = rearLenses[currentLensIndex]
        cameraController.openLens(lens, st)
    }

    private fun handleRawBundle(bundle: RawCaptureBundle) {
        val styleSnapshot = activeStyle
        val lutSnapshot = activeLut
        val alsoSaveDng = saveDngEnabled
        val devDeg = deviceOrientationDeg

        developHandler?.post {
            try {
                val sensorOrient = bundle.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val jpegRotation = (sensorOrient + devDeg) % 360

                // Optionally save unedited DNG before closing RAW image
                if (alsoSaveDng) {
                    try {
                        PhotoStorage.saveDngToGallery(
                            this, bundle.characteristics, bundle.captureResult, bundle.rawImage, jpegRotation
                        )
                    } catch (_: Exception) {
                    }
                }

                val params = SensorColorMath.extractParams(bundle.characteristics, bundle.captureResult)
                val developedBitmap = gpuDeveloper.developRaw(
                    rawImage = bundle.rawImage,
                    params = params,
                    result = bundle.captureResult,
                    style = styleSnapshot,
                    lut = lutSnapshot
                )
                bundle.rawImage.close()

                PhotoStorage.saveJpegToGallery(
                    context = this,
                    bitmap = developedBitmap,
                    rotationDegrees = jpegRotation,
                    styleTag = styleSnapshot.name
                )
                developedBitmap.recycle()

                runOnUiThread {
                    tvBusyIndicator.visibility = View.GONE
                    val dngNote = if (alsoSaveDng) " (+DNG)" else ""
                    Toast.makeText(this, "已保存至相册 · ${styleSnapshot.displayName}$dngNote", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                try { bundle.rawImage.close() } catch (_: Exception) {}
                runOnUiThread {
                    tvBusyIndicator.visibility = View.GONE
                    Toast.makeText(this, "RAW 显影出错: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                isCapturing.set(false)
            }
        }
    }

    private fun handleJpegFallback(jpegBytes: ByteArray, sensorOrient: Int) {
        val styleSnapshot = activeStyle
        val lutSnapshot = activeLut
        val devDeg = deviceOrientationDeg

        developHandler?.post {
            try {
                val src = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                    ?: throw IllegalStateException("解码图像失败")
                val styled = gpuDeveloper.stylizeBitmap(src, styleSnapshot, lutSnapshot)
                src.recycle()

                val jpegRotation = (sensorOrient + devDeg) % 360
                PhotoStorage.saveJpegToGallery(
                    context = this,
                    bitmap = styled,
                    rotationDegrees = jpegRotation,
                    styleTag = styleSnapshot.name
                )
                styled.recycle()

                runOnUiThread {
                    tvBusyIndicator.visibility = View.GONE
                    Toast.makeText(this, "已保存至相册 · ${styleSnapshot.displayName}", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvBusyIndicator.visibility = View.GONE
                    Toast.makeText(this, "保存失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                isCapturing.set(false)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        glViewfinder.onResume()
        orientationListener?.enable()
        if (surfaceTexture != null &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            tryOpenActiveLens()
        }
    }

    override fun onPause() {
        orientationListener?.disable()
        cameraController.close()
        glViewfinder.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        cameraController.close()
        previewRenderer.release()
        developHandler?.post { gpuDeveloper.release() }
        cameraThread?.quitSafely()
        developThread?.quitSafely()
        super.onDestroy()
    }
}
