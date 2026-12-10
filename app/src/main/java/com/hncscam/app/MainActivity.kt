package com.hncscam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.GLSurfaceView
import android.os.*
import android.provider.OpenableColumns
import android.view.MotionEvent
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
import com.hncscam.app.color.*
import com.hncscam.app.gl.OffscreenGpuDeveloper
import com.hncscam.app.gl.PreviewGlRenderer
import com.hncscam.app.storage.PhotoStorage
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var glViewfinder: GLSurfaceView
    private lateinit var focusRing: View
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
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var cameraThread: HandlerThread
    private lateinit var cameraHandler: Handler
    private lateinit var developThread: HandlerThread
    private lateinit var developHandler: Handler

    private val builtInTables = mutableMapOf<ColorStyle, HsvLookTable>()
    private var surfaceTexture: SurfaceTexture? = null
    private var rearLenses: List<CameraLensInfo> = emptyList()
    private var currentLensIndex = 0
    private var isCameraOpenRequested = false
    private var orientationListener: OrientationEventListener? = null
    private val styleButtons = mutableListOf<TextView>()

    @Volatile private var activeStyle = ColorStyle.HASSELBLAD_HNCS
    @Volatile private var importedDcp: ImportedColorAsset.DcpProfile? = null
    @Volatile private var importedLut: Rgb3dLut? = null
    @Volatile private var saveDngEnabled = false
    @Volatile private var deviceOrientationDeg = 0
    private val isCapturing = AtomicBoolean(false)

    private val captureTimeoutGuard = Runnable {
        if (isCapturing.compareAndSet(true, false)) {
            tvBusyIndicator.visibility = View.GONE
            toast("拍摄超时，请重试")
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true) tryOpenActiveLens()
        else toast("需要相机权限才能取景和拍照")
    }

    private val profilePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        val fileName = resolveDisplayName(uri)
        runCatching {
            val stream = contentResolver.openInputStream(uri) ?: error("无法读取文件")
            ExternalProfileLoader.loadAuto(fileName, stream)
        }.onSuccess { asset ->
            when (asset) {
                is ImportedColorAsset.DcpProfile -> {
                    importedDcp = asset
                    btnClearLut.visibility = View.VISIBLE
                    syncColorProfile()
                    val curveNote = if (asset.toneCurve != null) " + 曲线" else ""
                    toast("已载入 DCP 相机配置: ${asset.name}$curveNote")
                }
                is ImportedColorAsset.Lut3D -> {
                    importedLut = asset.lut
                    btnClearLut.visibility = View.VISIBLE
                    syncColorProfile()
                    toast("已载入 3D 色彩表: ${asset.lut.name}")
                }
            }
        }.onFailure {
            toast("导入失败: ${it.message}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        ColorStyle.entries.forEach { style ->
            builtInTables[style] = HsvLookTable.loadFromAsset(this, style.assetPath)
        }

        cameraThread = HandlerThread("CameraThread").apply { start() }
        cameraHandler = Handler(cameraThread.looper)
        developThread = HandlerThread("DevelopThread").apply { start() }
        developHandler = Handler(developThread.looper)

        setupCamera()
        setupViewfinder()
        setupControls()
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) deviceOrientationDeg = ((o + 45) / 90 * 90) % 360
            }
        }
    }

    private fun buildActiveProfile(): ActiveColorProfile {
        val dcp = importedDcp
        val style = activeStyle
        return if (dcp != null) {
            ActiveColorProfile(
                label = "DCP_${dcp.name}",
                sigmoid = ColorStyle.HASSELBLAD_HNCS.sigmoid,
                hsvLookTable = dcp.lookTable,
                dcpToneCurve = dcp.toneCurve,
                dcpExposureOffsetEv = dcp.baselineExposureEv,
                externalRgbLut = importedLut,
                isExternalDcp = true
            )
        } else {
            ActiveColorProfile(
                label = style.name,
                sigmoid = style.sigmoid,
                hsvLookTable = builtInTables.getValue(style),
                dcpToneCurve = null,
                dcpExposureOffsetEv = 0f,
                externalRgbLut = importedLut,
                isExternalDcp = false
            )
        }
    }

    private fun syncColorProfile() {
        previewRenderer.setColorProfile(buildActiveProfile())
        refreshStylePills()
        updateStatusHint()
    }

    private fun bindViews() {
        glViewfinder = findViewById(R.id.glViewfinder)
        focusRing = findViewById(R.id.focusRing)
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

    private fun setupCamera() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cameraController = DualCameraController(
            cameraManager = manager,
            backgroundHandler = cameraHandler,
            onCameraOpened = { lens, previewSize, isRaw ->
                previewRenderer.setCameraPreviewSize(previewSize, lens.sensorOrientation)
                runOnUiThread {
                    val mode = if (isRaw) "12-bit RAW" else "纯净模式"
                    tvPipelineBadge.text = "$mode · ${lens.eq35mm}mm"
                    btnToggleDng.visibility = if (isRaw) View.VISIBLE else View.GONE
                }
            },
            onRawReady = ::handleRawBundle,
            onJpegFallbackReady = ::handleJpegFallback,
            onError = { msg -> finishCapture(msg) }
        )
        rearLenses = cameraController.listRearLenses()
        btnSwitchLens.visibility = if (rearLenses.size > 1) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupViewfinder() {
        glViewfinder.setEGLContextClientVersion(3)
        glViewfinder.preserveEGLContextOnPause = true
        previewRenderer = PreviewGlRenderer(
            initialProfile = buildActiveProfile(),
            requestRenderCallback = { glViewfinder.requestRender() },
            onSurfaceTextureReady = { st ->
                surfaceTexture = st
                runOnUiThread { checkPermissionsAndStart() }
            }
        )
        glViewfinder.setRenderer(previewRenderer)
        glViewfinder.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        glViewfinder.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP && v.width > 0 && v.height > 0) {
                cameraController.focusAt(event.x / v.width, event.y / v.height)
                showFocusRing(event.x, event.y)
            }
            true
        }
    }

    private fun showFocusRing(x: Float, y: Float) {
        focusRing.animate().cancel()
        focusRing.x = x - focusRing.width / 2f
        focusRing.y = y - focusRing.height / 2f
        focusRing.scaleX = 1.35f; focusRing.scaleY = 1.35f; focusRing.alpha = 0.95f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(180).withEndAction {
            focusRing.animate().alpha(0f).setStartDelay(550).setDuration(250).start()
        }.start()
    }

    private fun setupControls() {
        val d = resources.displayMetrics.density
        ColorStyle.entries.forEach { style ->
            val pill = TextView(this).apply {
                text = style.displayName
                textSize = 13f
                setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, (10 * d).toInt(), 0) }
                setOnClickListener {
                    importedDcp = null
                    activeStyle = style
                    if (importedLut == null) btnClearLut.visibility = View.GONE
                    syncColorProfile()
                }
            }
            styleButtons.add(pill)
            stylePillContainer.addView(pill)
        }
        refreshStylePills()
        updateStatusHint()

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
                ContextCompat.getColor(this, if (saveDngEnabled) R.color.accent_hasselblad else R.color.text_secondary)
            )
        }

        btnImportLut.setOnClickListener { profilePickerLauncher.launch(arrayOf("*/*")) }
        btnClearLut.setOnClickListener {
            importedDcp = null
            importedLut = null
            btnClearLut.visibility = View.GONE
            syncColorProfile()
        }

        btnSwitchLens.setOnClickListener {
            if (rearLenses.size > 1) {
                currentLensIndex = (currentLensIndex + 1) % rearLenses.size
                tryOpenActiveLens(forceReopen = true)
            }
        }

        btnShutter.setOnClickListener {
            if (!isCapturing.compareAndSet(false, true)) return@setOnClickListener
            shutterFlash.alpha = 0.55f
            shutterFlash.animate().alpha(0f).setDuration(160).start()
            tvBusyIndicator.visibility = View.VISIBLE
            mainHandler.removeCallbacks(captureTimeoutGuard)
            mainHandler.postDelayed(captureTimeoutGuard, 6000L)
            cameraController.capturePhoto()
        }
    }

    private fun refreshStylePills() {
        val usingDcp = importedDcp != null
        ColorStyle.entries.forEachIndexed { i, style ->
            val on = !usingDcp && style == activeStyle
            styleButtons[i].setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            styleButtons[i].setTextColor(ContextCompat.getColor(this, if (on) R.color.text_primary else R.color.text_secondary))
        }
    }

    private fun updateStatusHint() {
        val baseText = importedDcp?.let { "外部 DCP: ${it.name}" } ?: activeStyle.subtitle
        val lutSuffix = importedLut?.let { " + ${it.name}" } ?: ""
        tvStatusHint.text = baseText + lutSuffix
    }

    private fun resolveDisplayName(uri: android.net.Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0).substringBeforeLast('.')
        }
        return "外部色彩"
    }

    private fun checkPermissionsAndStart() {
        val needed = buildList {
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = needed.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) tryOpenActiveLens() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun tryOpenActiveLens(forceReopen: Boolean = false) {
        val st = surfaceTexture ?: return
        if (isCameraOpenRequested && !forceReopen) return
        if (rearLenses.isEmpty()) { toast("未检测到可用后置摄像头"); return }
        isCameraOpenRequested = true
        cameraController.openLens(rearLenses[currentLensIndex], st)
    }

    private fun handleRawBundle(bundle: RawCaptureBundle) {
        val profile = buildActiveProfile()
        val displayLabel = importedDcp?.name ?: activeStyle.displayName
        val saveDng = saveDngEnabled
        val devDeg = deviceOrientationDeg

        developHandler.post {
            try {
                val orient = bundle.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val rot = (orient + devDeg) % 360
                if (saveDng) {
                    runCatching { PhotoStorage.saveDngToGallery(this, bundle.characteristics, bundle.captureResult, bundle.rawImage, rot) }
                }
                val params = SensorColorMath.extractParams(bundle.characteristics, bundle.captureResult)
                val bmp = gpuDeveloper.developRaw(bundle.rawImage, params, bundle.captureResult, profile)
                bundle.rawImage.close()
                PhotoStorage.saveJpegToGallery(this, bmp, rot, profile.label)
                bmp.recycle()
                finishCapture("已保存 · $displayLabel${if (saveDng) " (+DNG)" else ""}")
            } catch (e: Exception) {
                runCatching { bundle.rawImage.close() }
                finishCapture("RAW 显影出错: ${e.message}")
            }
        }
    }

    private fun handleJpegFallback(bytes: ByteArray, sensorOrient: Int) {
        val profile = buildActiveProfile()
        val displayLabel = importedDcp?.name ?: activeStyle.displayName
        val devDeg = deviceOrientationDeg

        developHandler.post {
            try {
                val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("图像解码失败")
                val styled = gpuDeveloper.stylizeBitmap(src, profile)
                src.recycle()
                PhotoStorage.saveJpegToGallery(this, styled, (sensorOrient + devDeg) % 360, profile.label)
                styled.recycle()
                finishCapture("已保存 · $displayLabel")
            } catch (e: Exception) {
                finishCapture("保存失败: ${e.message}")
            }
        }
    }

    private fun finishCapture(message: String) {
        mainHandler.removeCallbacks(captureTimeoutGuard)
        isCapturing.set(false)
        runOnUiThread {
            tvBusyIndicator.visibility = View.GONE
            toast(message)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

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
        isCameraOpenRequested = false
        orientationListener?.disable()
        cameraController.close()
        glViewfinder.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(captureTimeoutGuard)
        cameraController.close()
        previewRenderer.release()
        developHandler.post { gpuDeveloper.release() }
        cameraThread.quitSafely()
        developThread.quitSafely()
        super.onDestroy()
    }
}
