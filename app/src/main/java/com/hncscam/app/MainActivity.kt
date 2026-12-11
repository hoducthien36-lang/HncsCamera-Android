package com.hncscam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.*
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.hncscam.app.ai.*
import com.hncscam.app.camera.*
import com.hncscam.app.color.*
import com.hncscam.app.gl.GlKit
import com.hncscam.app.gl.OffscreenGpuDeveloper
import com.hncscam.app.gl.PreviewGlRenderer
import com.hncscam.app.storage.PhotoStorage
import com.hncscam.app.ui.CameraMenuHelper
import com.hncscam.app.ui.GridOverlayView
import com.hncscam.app.ui.MenuActionItem
import com.hncscam.app.ui.ProDialController
import com.hncscam.app.video.TenBitHlgVideoEncoder
import com.hncscam.app.video.VideoRecorderEngine
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var glViewfinder: GLSurfaceView
    private lateinit var gridOverlay: GridOverlayView
    private lateinit var focusRing: View
    private lateinit var shutterFlash: View
    private lateinit var tvPipelineBadge: TextView
    private lateinit var btnFlash: TextView
    private lateinit var btnProPanel: TextView
    private lateinit var btnMoreMenu: TextView
    private lateinit var moreMenuScroll: View
    private lateinit var moreMenuContainer: LinearLayout
    private lateinit var cameraPickerPopup: LinearLayout
    private lateinit var tvRecTimer: TextView
    private lateinit var tvZoomHud: TextView
    private lateinit var zoomPillContainer: LinearLayout
    private lateinit var tvStatusHint: TextView
    private lateinit var btnClearLut: TextView
    private lateinit var stylePillContainer: LinearLayout
    private lateinit var tabPhoto: TextView
    private lateinit var tabVideo: TextView
    private lateinit var btnVideoProfile: TextView
    private lateinit var btnGallery: View
    private lateinit var ivGalleryThumb: ImageView
    private lateinit var tvGalleryPlaceholder: TextView
    private lateinit var btnRefocusStudio: TextView
    private lateinit var btnShutter: View
    private lateinit var shutterInner: View
    private lateinit var btnCameraPicker: TextView
    private lateinit var tvBusyIndicator: TextView

    private lateinit var proDial: ProDialController
    private lateinit var previewRenderer: PreviewGlRenderer
    private lateinit var cameraController: DualCameraController
    private lateinit var videoRecorder: VideoRecorderEngine
    private var hlg10Encoder: TenBitHlgVideoEncoder? = null
    private lateinit var gyroStabilizer: GyroStabilizer
    private lateinit var npuEngine: LiteRtNpuEngine
    private val gpuDeveloper = OffscreenGpuDeveloper()
    private val portraitEngine = NeuralPortraitEngine()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var cameraThread: HandlerThread
    private lateinit var cameraHandler: Handler
    private lateinit var developThread: HandlerThread
    private lateinit var developHandler: Handler

    private val dayTables = mutableMapOf<ColorStyle, HsvLookTable>()
    private val tungTables = mutableMapOf<ColorStyle, HsvLookTable>()
    private val styleButtons = mutableListOf<TextView>()
    private var surfaceTexture: SurfaceTexture? = null
    private var detectedLenses: List<CameraLensInfo> = emptyList()
    private var activeLens: CameraLensInfo? = null
    private var isCameraOpenRequested = false
    private var orientationListener: OrientationEventListener? = null

    @Volatile private var activeStyle = ColorStyle.HASSELBLAD_HNCS
    @Volatile private var importedDcp: ImportedColorAsset.DcpProfile? = null
    @Volatile private var importedLut: Rgb3dLut? = null
    @Volatile private var rawCaptureMode = RawCaptureMode.ZSL_INSTANT
    @Volatile private var npuDenoiseEnabled = true
    @Volatile private var mixedWbEnabled = true
    @Volatile private var halationEnabled = true
    @Volatile private var ultraHdrEnabled = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @Volatile private var bokehMode = OpticalBokehMode.OFF
    @Volatile private var saveDngEnabled = false
    @Volatile private var focusNormX = 0.5f
    @Volatile private var focusNormY = 0.5f
    @Volatile private var deviceOrientationDeg = 0

    private var flashMode = FlashMode.OFF
    private var stabilizationMode = StabilizationMode.HYBRID
    private var videoProfile = VideoColorProfile.GRADED_4K
    private var gridVisible = false
    private var nightBoostEnabled = false
    private var isVideoMode = false
    private var isRecording = false
    private var recordingUsingHlg10 = false
    private var recordStartMs = 0L
    private var activeVideoQuality = "4K HEVC"
    private var lastMediaUri: Uri? = null
    private var lastMediaIsVideo = false
    private var isPinching = false

    private val isTriggeringShutter = AtomicBoolean(false)
    private val pendingDevJobs = AtomicInteger(0)
    private val shutterUnlockGuard = Runnable { isTriggeringShutter.set(false) }
    private val hideZoomHudRunnable = Runnable { tvZoomHud.visibility = View.GONE }
    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val sec = ((SystemClock.elapsedRealtime() - recordStartMs) / 1000L).coerceAtLeast(0L)
            tvRecTimer.text = String.format(Locale.US, "● %02d:%02d · %s", sec / 60, sec % 60, activeVideoQuality)
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { g ->
        if (g[Manifest.permission.CAMERA] == true) tryOpenActiveLens() else toast("需要相机权限才能取景和拍照")
    }
    private val audioPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        beginVideoRecording(withAudio = granted)
    }
    private val profilePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        val name = resolveDisplayName(uri)
        runCatching { ExternalProfileLoader.loadAuto(name, contentResolver.openInputStream(uri) ?: error("无法读取文件")) }
            .onSuccess { asset ->
                when (asset) {
                    is ImportedColorAsset.DcpProfile -> { importedDcp = asset; toast("已载入 DCP: ${asset.name}") }
                    is ImportedColorAsset.Lut3D -> { importedLut = asset.lut; toast("已载入 LUT: ${asset.lut.name}") }
                }
                btnClearLut.visibility = View.VISIBLE; syncColorProfile()
            }.onFailure { toast("导入失败: ${it.message}") }
    }
    private val cloneColorLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        val name = resolveDisplayName(uri)
        toast("正在提取参考图色调...")
        developHandler.post {
            runCatching { ReferenceColorCloner.cloneFromStream(name, contentResolver.openInputStream(uri) ?: error("读取失败")) }
                .onSuccess { cloned ->
                    importedDcp = cloned
                    runOnUiThread { btnClearLut.visibility = View.VISIBLE; syncColorProfile(); toast("偷色成功 · ${cloned.name}") }
                }.onFailure { runOnUiThread { toast("偷色失败: ${it.message}") } }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.colorMode = ActivityInfo.COLOR_MODE_HDR
        setContentView(R.layout.activity_main)

        bindViews()
        videoRecorder = VideoRecorderEngine(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) hlg10Encoder = TenBitHlgVideoEncoder(this)
        npuEngine = LiteRtNpuEngine(this)
        gyroStabilizer = GyroStabilizer(this).apply {
            onHorizonChanged = { deg -> runOnUiThread { gridOverlay.updateHorizonRoll(deg) } }
        }
        ColorStyle.entries.forEach { s ->
            dayTables[s] = HsvLookTable.loadFromAsset(this, s.dayAssetPath)
            tungTables[s] = HsvLookTable.loadFromAsset(this, s.tungAssetPath)
        }
        cameraThread = HandlerThread("CameraThread").apply { start() }
        cameraHandler = Handler(cameraThread.looper)
        developThread = HandlerThread("DevelopThread").apply { start() }
        developHandler = Handler(developThread.looper)

        setupCamera()
        setupControls()
        setupViewfinder()
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) deviceOrientationDeg = ((o + 45) / 90 * 90) % 360
            }
        }
    }

    private fun bindViews() {
        glViewfinder = findViewById(R.id.glViewfinder)
        gridOverlay = findViewById(R.id.gridOverlay)
        focusRing = findViewById(R.id.focusRing)
        shutterFlash = findViewById(R.id.shutterFlash)
        tvPipelineBadge = findViewById(R.id.tvPipelineBadge)
        btnFlash = findViewById(R.id.btnFlash)
        btnProPanel = findViewById(R.id.btnProPanel)
        btnMoreMenu = findViewById(R.id.btnMoreMenu)
        moreMenuScroll = findViewById(R.id.moreMenuScroll)
        moreMenuContainer = findViewById(R.id.moreMenuContainer)
        cameraPickerPopup = findViewById(R.id.cameraPickerPopup)
        tvRecTimer = findViewById(R.id.tvRecTimer)
        tvZoomHud = findViewById(R.id.tvZoomHud)
        zoomPillContainer = findViewById(R.id.zoomPillContainer)
        tvStatusHint = findViewById(R.id.tvStatusHint)
        btnClearLut = findViewById(R.id.btnClearLut)
        stylePillContainer = findViewById(R.id.stylePillContainer)
        tabPhoto = findViewById(R.id.tabPhoto)
        tabVideo = findViewById(R.id.tabVideo)
        btnVideoProfile = findViewById(R.id.btnVideoProfile)
        btnGallery = findViewById(R.id.btnGallery)
        ivGalleryThumb = findViewById(R.id.ivGalleryThumb)
        tvGalleryPlaceholder = findViewById(R.id.tvGalleryPlaceholder)
        btnRefocusStudio = findViewById(R.id.btnRefocusStudio)
        btnShutter = findViewById(R.id.btnShutter)
        shutterInner = findViewById(R.id.shutterInner)
        btnCameraPicker = findViewById(R.id.btnCameraPicker)
        tvBusyIndicator = findViewById(R.id.tvBusyIndicator)
    }

    private fun setupCamera() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cameraController = DualCameraController(
            cameraManager = manager,
            backgroundHandler = cameraHandler,
            onCameraOpened = { lens, previewSize, isRaw, hwEisActive, zslActive, is50Mp ->
                previewRenderer.setCameraPreviewSize(previewSize, lens.sensorOrientation)
                previewRenderer.setSoftwareGyroEisEnabled(stabilizationMode == StabilizationMode.HYBRID && !hwEisActive)
                runOnUiThread {
                    val modeTag = when {
                        isVideoMode -> videoProfile.label
                        is50Mp -> "${lens.fullSensorMp}MP 全像素"
                        isRaw && zslActive -> "ZSL RAW"
                        isRaw -> rawCaptureMode.label
                        else -> "纯净模式"
                    }
                    tvPipelineBadge.text = "${lens.role.label} ${lens.eq35mm}mm f/${String.format(Locale.US, "%.1f", lens.aperture)} · $modeTag"
                    btnFlash.visibility = if (lens.hasFlash) View.VISIBLE else View.GONE
                    btnCameraPicker.text = "${lens.role.label} ▾"
                    proDial.bindLensTelemetry(lens, isRaw, is50Mp, isVideoMode)
                    rebuildZoomPills(lens, cameraController.currentZoom())
                    refreshPopups()
                }
            },
            onPreviewIlluminantChanged = { w -> previewRenderer.setLiveIlluminantDayWeight(w) },
            onLowLightBoostStateChanged = { active -> if (active && nightBoostEnabled) runOnUiThread { toast("硬件夜视增强已自动激活") } },
            onRawBurstReady = { snaps, zsl, nd -> handleRawBurst(snaps, zsl, nd) },
            onJpegFallbackReady = ::handleJpegFallback,
            onError = { msg ->
                isTriggeringShutter.set(false)
                mainHandler.removeCallbacks(shutterUnlockGuard)
                runOnUiThread { toast(msg) }
            }
        )
        detectedLenses = cameraController.detectAllLenses()
        activeLens = detectedLenses.firstOrNull { it.role == LensRole.MAIN } ?: detectedLenses.firstOrNull()
        btnCameraPicker.text = "${activeLens?.role?.label ?: "主摄"} ▾"
    }

    private fun refreshPopups() {
        CameraMenuHelper.populateLensPicker(this, cameraPickerPopup, detectedLenses, activeLens) { lens ->
            cameraPickerPopup.visibility = View.GONE
            if (isRecording) { toast("请先停止录像再切换摄像头"); return@populateLensPicker }
            if (lens != activeLens) {
                activeLens = lens
                proDial.resetManualFocus()
                tryOpenActiveLens(forceReopen = true)
            }
        }
        val items = listOf(
            MenuActionItem("一键偷色（以图克隆）", highlighted = true) { moreMenuScroll.visibility = View.GONE; cloneColorLauncher.launch(arrayOf("image/*")) },
            MenuActionItem("导入外部色彩 (.dcp/.cube/.png)") { moreMenuScroll.visibility = View.GONE; profilePickerLauncher.launch(arrayOf("*/*")) },
            MenuActionItem("拍摄引擎：${rawCaptureMode.label}", highlighted = rawCaptureMode != RawCaptureMode.SINGLE_RAW) {
                rawCaptureMode = rawCaptureMode.next()
                cameraController.setZslEnabled(!isVideoMode && rawCaptureMode == RawCaptureMode.ZSL_INSTANT)
                refreshPopups()
            },
            MenuActionItem(bokehMode.label, highlighted = bokehMode != OpticalBokehMode.OFF) { bokehMode = bokehMode.next(); refreshPopups() },
            MenuActionItem(stabilizationMode.label, highlighted = stabilizationMode != StabilizationMode.OFF) {
                stabilizationMode = stabilizationMode.next()
                cameraController.updateStabilizationMode(stabilizationMode) { hwEis ->
                    previewRenderer.setSoftwareGyroEisEnabled(stabilizationMode == StabilizationMode.HYBRID && !hwEis)
                }
                refreshPopups()
            },
            MenuActionItem("NPU 神经降噪：${if (npuDenoiseEnabled) "开" else "关"}", highlighted = npuDenoiseEnabled) { npuDenoiseEnabled = !npuDenoiseEnabled; refreshPopups() },
            MenuActionItem("NPU 混合光分区WB：${if (mixedWbEnabled) "开" else "关"}", highlighted = mixedWbEnabled) { mixedWbEnabled = !mixedWbEnabled; refreshPopups() },
            MenuActionItem("物理胶片光晕 (Halation)：${if (halationEnabled) "开" else "关"}", highlighted = halationEnabled) { halationEnabled = !halationEnabled; refreshPopups() },
            MenuActionItem("Ultra HDR 发光照片：${if (ultraHdrEnabled) "开" else "关"}", highlighted = ultraHdrEnabled) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ultraHdrEnabled = !ultraHdrEnabled
                else toast("Ultra HDR 需要 Android 14 及以上系统")
                refreshPopups()
            },
            MenuActionItem("暗光夜视取景：${if (nightBoostEnabled) "开" else "关"}", highlighted = nightBoostEnabled) {
                nightBoostEnabled = !nightBoostEnabled
                cameraController.updateLowLightBoost(nightBoostEnabled)
                previewRenderer.setNightPreviewBoost(if (nightBoostEnabled && activeLens?.supportsLowLightBoost != true) 2.2f else 1.0f)
                refreshPopups()
            },
            MenuActionItem("三分线网格 + 水平仪：${if (gridVisible) "开" else "关"}", highlighted = gridVisible) {
                gridVisible = !gridVisible; gridOverlay.visibility = if (gridVisible) View.VISIBLE else View.GONE; refreshPopups()
            },
            MenuActionItem("同时保存 DNG 原片：${if (saveDngEnabled) "开" else "关"}", highlighted = saveDngEnabled) { saveDngEnabled = !saveDngEnabled; refreshPopups() },
            MenuActionItem("iQOO 硬件与算力体检报告") { moreMenuScroll.visibility = View.GONE; ProDialController.showHardwareDiagnostics(this, detectedLenses) }
        )
        CameraMenuHelper.populateMenu(this, moreMenuContainer, items)
    }

    private fun rebuildZoomPills(lens: CameraLensInfo, currentZoom: Float) {
        zoomPillContainer.removeAllViews()
        if (lens.maxZoom <= 1.15f && lens.minZoom >= 0.95f) return
        val stops = buildList {
            if (lens.minZoom <= 0.75f) add(lens.minZoom)
            add(1.0f)
            if (lens.maxZoom >= 2.0f) add(2.0f)
            if (lens.maxZoom >= 3.0f) add(3.0f)
            if (lens.maxZoom >= 5.0f) add(5.0f)
        }.distinct()
        val d = resources.displayMetrics.density
        stops.forEach { stop ->
            val on = abs(currentZoom - stop) < 0.12f
            val label = if (stop < 1f) String.format(Locale.US, "%.1fx", stop) else "${stop.toInt()}x"
            zoomPillContainer.addView(TextView(this).apply {
                text = label; textSize = 11f
                setPadding((11 * d).toInt(), (4 * d).toInt(), (11 * d).toInt(), (4 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins((4 * d).toInt(), 0, (4 * d).toInt(), 0) }
                setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_badge)
                setTextColor(ContextCompat.getColor(this@MainActivity, if (on) R.color.text_primary else R.color.text_secondary))
                setOnClickListener { rebuildZoomPills(lens, cameraController.updateZoomRatio(stop)) }
            })
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupViewfinder() {
        glViewfinder.setEGLContextClientVersion(3)
        glViewfinder.setEGLConfigChooser(GlKit.RecordableEglConfigChooser())
        glViewfinder.preserveEGLContextOnPause = true
        previewRenderer = PreviewGlRenderer(
            initialProfile = buildActiveProfile(),
            gyroStabilizer = gyroStabilizer,
            requestRenderCallback = { glViewfinder.requestRender() },
            onSurfaceTextureReady = { st ->
                surfaceTexture = st
                runOnUiThread { isCameraOpenRequested = false; checkPermissionsAndStart() }
            }
        )
        glViewfinder.setRenderer(previewRenderer)
        glViewfinder.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { isPinching = true; return true }
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val lens = activeLens ?: return false
                val next = cameraController.updateZoomRatio(cameraController.currentZoom() * d.scaleFactor)
                tvZoomHud.text = String.format(Locale.US, "%.1fx", next)
                tvZoomHud.visibility = View.VISIBLE
                mainHandler.removeCallbacks(hideZoomHudRunnable)
                mainHandler.postDelayed(hideZoomHudRunnable, 750L)
                rebuildZoomPills(lens, next)
                return true
            }
            override fun onScaleEnd(d: ScaleGestureDetector) { mainHandler.postDelayed({ isPinching = false }, 180L) }
        })

        glViewfinder.setOnTouchListener { v, ev ->
            scaleDetector.onTouchEvent(ev)
            if (ev.action == MotionEvent.ACTION_UP && !isPinching && ev.pointerCount == 1) {
                if (cameraPickerPopup.visibility == View.VISIBLE || moreMenuScroll.visibility == View.VISIBLE) {
                    cameraPickerPopup.visibility = View.GONE; moreMenuScroll.visibility = View.GONE
                } else if (v.width > 0 && v.height > 0) {
                    focusNormX = (ev.x / v.width).coerceIn(0.05f, 0.95f)
                    focusNormY = (ev.y / v.height).coerceIn(0.05f, 0.95f)
                    cameraController.focusAt(focusNormX, focusNormY)
                    showFocusRing(ev.x, ev.y)
                }
            }
            true
        }
    }

    private fun showFocusRing(x: Float, y: Float) {
        focusRing.animate().cancel()
        focusRing.x = x - focusRing.width / 2f; focusRing.y = y - focusRing.height / 2f
        focusRing.scaleX = 1.35f; focusRing.scaleY = 1.35f; focusRing.alpha = 0.95f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(170).withEndAction {
            focusRing.animate().alpha(0f).setStartDelay(550).setDuration(240).start()
        }.start()
    }

    private fun setupControls() {
        proDial = ProDialController(
            context = this,
            root = findViewById(R.id.rootContainer),
            onEvChanged = { ev -> cameraController.updateExposureEv(ev) },
            onHybridAeChanged = { mode, iso, expNs -> cameraController.updateHybridAe(mode, iso, expNs) },
            onManualFocusChanged = { on, diopters ->
                if (::previewRenderer.isInitialized) previewRenderer.setFocusPeakingEnabled(on)
                cameraController.updateManualFocus(on, diopters)
            },
            onManualWbChanged = { on, k -> cameraController.updateManualWb(on, k, 0) },
            onFullRes50MpToggled = { on -> cameraController.setFullResolution50Mp(on) }
        )

        val d = resources.displayMetrics.density
        ColorStyle.entries.forEach { style ->
            val pill = TextView(this).apply {
                text = style.displayName; textSize = 12f
                setPadding((14 * d).toInt(), (7 * d).toInt(), (14 * d).toInt(), (7 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(0, 0, (8 * d).toInt(), 0) }
                setOnClickListener {
                    importedDcp = null; activeStyle = style
                    if (importedLut == null) btnClearLut.visibility = View.GONE
                    syncColorProfile()
                }
            }
            styleButtons.add(pill); stylePillContainer.addView(pill)
        }
        refreshStylePills(); updateStatusHint(); refreshPopups()

        btnFlash.setOnClickListener {
            flashMode = flashMode.next()
            btnFlash.text = flashMode.label
            btnFlash.setTextColor(ContextCompat.getColor(this, if (flashMode == FlashMode.OFF) R.color.text_secondary else R.color.accent_hasselblad))
            cameraController.updateFlashMode(flashMode)
        }
        btnProPanel.setOnClickListener {
            val shown = proDial.toggleVisibility()
            btnProPanel.setTextColor(ContextCompat.getColor(this, if (shown) R.color.accent_hasselblad else R.color.text_primary))
        }
        btnMoreMenu.setOnClickListener {
            cameraPickerPopup.visibility = View.GONE; refreshPopups()
            moreMenuScroll.visibility = if (moreMenuScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        btnClearLut.setOnClickListener { importedDcp = null; importedLut = null; btnClearLut.visibility = View.GONE; syncColorProfile() }
        tabPhoto.setOnClickListener { if (!isRecording) setCaptureMode(video = false) }
        tabVideo.setOnClickListener { if (!isRecording) setCaptureMode(video = true) }

        btnVideoProfile.setOnClickListener {
            if (isRecording) { toast("请先停止录像"); return@setOnClickListener }
            var next = videoProfile.next()
            if (next == VideoColorProfile.HLG10_HDR && (activeLens?.supportsHlg10 != true || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)) next = VideoColorProfile.APV_MASTER
            if (next == VideoColorProfile.APV_MASTER && (Build.VERSION.SDK_INT < 36 || !TenBitHlgVideoEncoder.isApvHardwareEncoderAvailable())) {
                toast("系统未开放 APV 编码器，已切至 Cinema Log"); next = VideoColorProfile.CINEMA_LOG
            }
            videoProfile = next; btnVideoProfile.text = videoProfile.label
        }
        btnCameraPicker.setOnClickListener {
            moreMenuScroll.visibility = View.GONE
            if (detectedLenses.size <= 1) toast("仅识别到 1 个摄像头")
            else cameraPickerPopup.visibility = if (cameraPickerPopup.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        btnGallery.setOnClickListener {
            val uri = lastMediaUri ?: run { toast("还没有拍摄的照片或视频"); return@setOnClickListener }
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, if (lastMediaIsVideo) "video/mp4" else "image/jpeg")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }.onFailure { toast("无法打开系统相册") }
        }
        btnRefocusStudio.setOnClickListener {
            if (RefocusSessionCache.latestPhoto != null) runCatching { startActivity(Intent(this, EnhanceStudioActivity::class.java)) }
        }
        btnShutter.setOnClickListener {
            cameraPickerPopup.visibility = View.GONE; moreMenuScroll.visibility = View.GONE
            if (isVideoMode) {
                if (isRecording) stopVideoRecording() else requestStartVideoRecording()
            } else {
                if (pendingDevJobs.get() >= 3) { toast("后台队列已满，请稍候"); return@setOnClickListener }
                if (!isTriggeringShutter.compareAndSet(false, true)) return@setOnClickListener
                shutterFlash.alpha = 0.45f; shutterFlash.animate().alpha(0f).setDuration(120).start()
                mainHandler.removeCallbacks(shutterUnlockGuard); mainHandler.postDelayed(shutterUnlockGuard, 3500L)
                val lens = activeLens
                val rot = if (lens != null) computePhotoRotation(lens.sensorOrientation, lens.isFront, deviceOrientationDeg) else 90
                cameraController.capturePhoto(rawCaptureMode, rot)
            }
        }
    }

    private fun setCaptureMode(video: Boolean) {
        if (isVideoMode == video) return
        isVideoMode = video
        tabPhoto.setTextColor(ContextCompat.getColor(this, if (!video) R.color.accent_hasselblad else R.color.text_secondary))
        tabVideo.setTextColor(ContextCompat.getColor(this, if (video) R.color.accent_hasselblad else R.color.text_secondary))
        btnVideoProfile.visibility = if (video) View.VISIBLE else View.GONE
        cameraController.setZslEnabled(!video && rawCaptureMode == RawCaptureMode.ZSL_INSTANT)
        updateShutterAppearance()
    }

    private fun updateShutterAppearance() {
        val d = resources.displayMetrics.density
        val lp = shutterInner.layoutParams
        when {
            isRecording -> { lp.width = (30 * d).toInt(); lp.height = (30 * d).toInt(); shutterInner.setBackgroundResource(R.drawable.bg_shutter_stop) }
            isVideoMode -> { lp.width = (56 * d).toInt(); lp.height = (56 * d).toInt(); shutterInner.setBackgroundResource(R.drawable.bg_shutter_video) }
            else -> { lp.width = (56 * d).toInt(); lp.height = (56 * d).toInt(); shutterInner.setBackgroundResource(R.drawable.bg_shutter_inner) }
        }
        shutterInner.layoutParams = lp
    }

    private fun requestStartVideoRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) beginVideoRecording(true)
        else audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun beginVideoRecording(withAudio: Boolean) {
        val wantTenBit = (videoProfile == VideoColorProfile.HLG10_HDR || videoProfile == VideoColorProfile.APV_MASTER)
        if (wantTenBit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && activeLens?.supportsHlg10 == true && hlg10Encoder != null) {
            runCatching {
                val lens = activeLens!!
                val rot = computePhotoRotation(lens.sensorOrientation, lens.isFront, deviceOrientationDeg)
                val started = hlg10Encoder!!.start(withAudio, rot, preferApv = (videoProfile == VideoColorProfile.APV_MASTER))
                activeVideoQuality = started.qualityLabel; recordingUsingHlg10 = true
                cameraController.reconfigureForHlg10Video(started.inputSurface)
                isRecording = true; recordStartMs = SystemClock.elapsedRealtime()
                tvRecTimer.visibility = View.VISIBLE; mainHandler.post(recTimerRunnable); updateShutterAppearance()
            }.onFailure { recordingUsingHlg10 = false; startGlVideoRecording(withAudio, false) }
            return
        }
        recordingUsingHlg10 = false
        startGlVideoRecording(withAudio, cinemaLog = (videoProfile == VideoColorProfile.CINEMA_LOG))
    }

    private fun startGlVideoRecording(withAudio: Boolean, cinemaLog: Boolean) {
        runCatching {
            val started = videoRecorder.start(withAudio, if (cinemaLog) "CinemaLog" else activeStyle.name)
            activeVideoQuality = if (cinemaLog) "${started.qualityLabel} Log" else started.qualityLabel
            previewRenderer.startVideoSurface(started.inputSurface, started.width, started.height, cinemaLog)
            isRecording = true; recordStartMs = SystemClock.elapsedRealtime()
            tvRecTimer.visibility = View.VISIBLE; mainHandler.post(recTimerRunnable); updateShutterAppearance()
        }.onFailure { toast("启动录像失败: ${it.message}") }
    }

    private fun stopVideoRecording() {
        if (!isRecording) return
        isRecording = false; mainHandler.removeCallbacks(recTimerRunnable); tvRecTimer.visibility = View.GONE; updateShutterAppearance()
        val wasHlg10 = recordingUsingHlg10; recordingUsingHlg10 = false
        val tag = when { wasHlg10 -> "HLG10"; videoProfile == VideoColorProfile.CINEMA_LOG -> "CinemaLog"; else -> activeStyle.name }
        if (wasHlg10 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cameraController.reconfigureForHlg10Video(null)
            developHandler.postDelayed({ saveVideoFile(hlg10Encoder?.stopAndReturnFile(), tag, "10-bit HDR 视频已保存") }, 150L)
        } else {
            previewRenderer.stopVideoSurface()
            developHandler.postDelayed({ saveVideoFile(videoRecorder.stopAndReturnFile(), tag, "视频已保存至相册") }, 120L)
        }
    }

    private fun saveVideoFile(file: java.io.File?, tag: String, msg: String) {
        if (file == null) { runOnUiThread { toast("录像时间过短，未保存") }; return }
        val thumb = runCatching { MediaMetadataRetriever().run { setDataSource(file.absolutePath); val f = getFrameAtTime(0); release(); f } }.getOrNull()
        runCatching { PhotoStorage.saveVideoToGallery(this, file, tag) }
            .onSuccess { uri -> runOnUiThread { updateGalleryThumb(uri, true, thumb); toast(msg) } }
            .onFailure { e -> runOnUiThread { toast("保存视频失败: ${e.message}") } }
    }

    private fun buildActiveProfile(): ActiveColorProfile {
        val dcp = importedDcp; val style = activeStyle
        return if (dcp != null) ActiveColorProfile("DCP_${dcp.name}", ColorStyle.HASSELBLAD_HNCS.sigmoid, dcp.lookTable, dcp.lookTable, false, dcp.toneCurve, dcp.baselineExposureEv, importedLut, true)
        else ActiveColorProfile(style.name, style.sigmoid, dayTables.getValue(style), tungTables.getValue(style), style.useHasselbladRgb, null, 0f, importedLut, false)
    }

    private fun syncColorProfile() { if (::previewRenderer.isInitialized) previewRenderer.setColorProfile(buildActiveProfile()); refreshStylePills(); updateStatusHint() }
    private fun refreshStylePills() {
        val usingDcp = importedDcp != null
        ColorStyle.entries.forEachIndexed { i, s ->
            val on = !usingDcp && s == activeStyle
            styleButtons[i].setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            styleButtons[i].setTextColor(ContextCompat.getColor(this, if (on) R.color.text_primary else R.color.text_secondary))
        }
    }
    private fun updateStatusHint() {
        tvStatusHint.text = (importedDcp?.let { "外部/偷色: ${it.name}" } ?: activeStyle.subtitle) + (importedLut?.let { " + ${it.name}" } ?: "")
    }
    private fun resolveDisplayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0).substringBeforeLast('.') else "外部色彩" } ?: "外部色彩"

    private fun checkPermissionsAndStart() {
        val missing = buildList {
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) tryOpenActiveLens() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun tryOpenActiveLens(forceReopen: Boolean = false) {
        val st = surfaceTexture ?: return
        if (st.isReleased || (isCameraOpenRequested && !forceReopen)) return
        val lens = activeLens ?: run { toast("未检测到可用摄像头"); return }
        isCameraOpenRequested = true
        cameraController.openLens(lens, st, enableZsl = !isVideoMode && rawCaptureMode == RawCaptureMode.ZSL_INSTANT, enableFullRes = !isVideoMode && proDial.fullRes50MpEnabled)
    }

    private fun computePhotoRotation(sensorOrient: Int, isFront: Boolean, devDeg: Int) =
        if (isFront) (sensorOrient - devDeg + 360) % 360 else (sensorOrient + devDeg) % 360

    private fun makeSmallThumb(src: Bitmap, rotDeg: Int): Bitmap {
        val s = 160f / maxOf(src.width, src.height).coerceAtLeast(1)
        val m = Matrix().apply { postScale(s, s); if (rotDeg != 0) postRotate(rotDeg.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun updateGalleryThumb(uri: Uri, isVideo: Boolean, thumb: Bitmap?) {
        lastMediaUri = uri; lastMediaIsVideo = isVideo
        if (thumb != null) { ivGalleryThumb.setImageBitmap(thumb); tvGalleryPlaceholder.visibility = View.GONE }
    }

    private fun updateQueueBadge() {
        val cnt = pendingDevJobs.get()
        runOnUiThread { tvBusyIndicator.text = "后台洗片 $cnt"; tvBusyIndicator.visibility = if (cnt > 0) View.VISIBLE else View.GONE }
    }

    private fun handleRawBurst(frames: List<RawFrameSnapshot>, fromZsl: Boolean, isElectronicNd: Boolean) {
        isTriggeringShutter.set(false); mainHandler.removeCallbacks(shutterUnlockGuard)
        pendingDevJobs.incrementAndGet(); updateQueueBadge()

        val profile = buildActiveProfile(); val label = importedDcp?.name ?: activeStyle.displayName
        val saveDng = saveDngEnabled; val devDeg = deviceOrientationDeg; val ev = proDial.currentEv
        val useNpu = npuDenoiseEnabled; val useMixedWb = mixedWbEnabled; val useUltraHdr = ultraHdrEnabled
        val activeBokeh = bokehMode; val stab = stabilizationMode; val fx = focusNormX; val fy = focusNormY
        val halation = if (halationEnabled) (if (activeStyle == ColorStyle.LEICA_CLASSIC || activeStyle == ColorStyle.SONY_FL_FILM) 0.65f else 0.32f) else 0f

        developHandler.post {
            try {
                val ordered = if (stab != StabilizationMode.OFF) gyroStabilizer.promoteSteadiestFrameFirst(frames) else frames
                val ref = ordered.first()
                val rot = computePhotoRotation(ref.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, ref.isFront, devDeg)
                if (saveDng) runCatching { PhotoStorage.saveDngBufferToGallery(this, ref.characteristics, ref.captureResult, ref.bayerBuffer, ref.width, ref.height, rot) }

                val params = SensorColorMath.extractParams(ref.characteristics, ref.captureResult)
                val dev = gpuDeveloper.developRawBurst(
                    ordered, params, profile, ev, ref.zoomRatio, rot, isElectronicNd,
                    useUltraHdr, useNpu, useMixedWb, npuEngine, activeBokeh, portraitEngine, fx, fy, halation
                )
                dev.depthMap?.let { RefocusSessionCache.store(dev.bitmap, it, profile.label, activeBokeh) }
                val saveRot = if (dev.alreadyRotatedUpright) 0 else rot
                val uri = PhotoStorage.saveJpegToGallery(this, dev.bitmap, saveRot, profile.label, preserveUltraHdr = dev.hasUltraHdrGainmap)
                val thumb = makeSmallThumb(dev.bitmap, saveRot)
                val mpActual = ((dev.bitmap.width.toLong() * dev.bitmap.height.toLong()) / 1_000_000.0).roundToInt()
                dev.bitmap.recycle()

                val tags = buildString {
                    when {
                        ref.isFullMaxRes -> append(" · ${mpActual}MP全像素")
                        isElectronicNd -> append(" · 电子ND")
                        dev.mergeEngineTag != null -> append(" · ${dev.mergeEngineTag}")
                        fromZsl -> append(" · ZSL${frames.size}帧")
                        frames.size > 1 -> append(" · ${frames.size}帧HDR+")
                    }
                    if (dev.appliedMixedWb) append(" · 分区WB")
                    dev.npuBackendTag?.let { append(" · ${it}降噪") }
                    if (dev.hasUltraHdrGainmap) append(" · UltraHDR")
                    if (saveDng) append(" +DNG")
                }
                finishJob("已保存 · $label$tags", uri, thumb, dev.depthMap != null)
            } catch (e: Exception) {
                finishJob("RAW 显影出错: ${e.message}")
            }
        }
    }

    private fun handleJpegFallback(bytes: ByteArray, lens: CameraLensInfo) {
        isTriggeringShutter.set(false); mainHandler.removeCallbacks(shutterUnlockGuard)
        pendingDevJobs.incrementAndGet(); updateQueueBadge()

        val profile = buildActiveProfile(); val label = importedDcp?.name ?: activeStyle.displayName; val activeBokeh = bokehMode
        developHandler.post {
            try {
                val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("图像解码失败")
                val exifRot = runCatching { ExifInterface(ByteArrayInputStream(bytes)).rotationDegrees }.getOrDefault(0)
                val dev = gpuDeveloper.stylizeBitmap(src, profile, exifRot, activeBokeh, portraitEngine)
                src.recycle()
                dev.depthMap?.let { RefocusSessionCache.store(dev.bitmap, it, profile.label, activeBokeh) }
                val saveRot = if (dev.alreadyRotatedUpright) 0 else exifRot
                val uri = PhotoStorage.saveJpegToGallery(this, dev.bitmap, saveRot, profile.label)
                val thumb = makeSmallThumb(dev.bitmap, saveRot)
                val mpActual = ((dev.bitmap.width.toLong() * dev.bitmap.height.toLong()) / 1_000_000.0).roundToInt()
                dev.bitmap.recycle()
                finishJob("已保存 · $label · ${mpActual}MP", uri, thumb, dev.depthMap != null)
            } catch (e: Exception) {
                finishJob("保存失败: ${e.message}")
            }
        }
    }

    private fun finishJob(msg: String, uri: Uri? = null, thumb: Bitmap? = null, hasDepth: Boolean = false) {
        pendingDevJobs.decrementAndGet().coerceAtLeast(0); updateQueueBadge()
        runOnUiThread {
            if (uri != null) updateGalleryThumb(uri, false, thumb)
            if (hasDepth) btnRefocusStudio.visibility = View.VISIBLE
            toast(msg)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onResume() {
        super.onResume(); glViewfinder.onResume(); orientationListener?.enable(); gyroStabilizer.start()
        if (surfaceTexture != null && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) tryOpenActiveLens()
    }

    override fun onPause() {
        if (isRecording) stopVideoRecording()
        isCameraOpenRequested = false; gyroStabilizer.stop(); orientationListener?.disable()
        cameraController.close(); glViewfinder.onPause(); super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null); gyroStabilizer.stop(); videoRecorder.stopAndDiscard()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) hlg10Encoder?.stopAndDiscard()
        cameraController.close(); previewRenderer.release()
        developHandler.post { gpuDeveloper.release(); portraitEngine.release(); npuEngine.release() }
        cameraThread.quitSafely(); developThread.quitSafely(); super.onDestroy()
    }
}
