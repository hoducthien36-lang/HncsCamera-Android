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
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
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
import com.hncscam.app.camera.*
import com.hncscam.app.color.*
import com.hncscam.app.gl.GlKit
import com.hncscam.app.gl.OffscreenGpuDeveloper
import com.hncscam.app.gl.PreviewGlRenderer
import com.hncscam.app.storage.CameraPrefs
import com.hncscam.app.storage.PhotoSessionCache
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
    private lateinit var cameraPickerScroll: View
    private lateinit var cameraPickerPopup: LinearLayout
    private lateinit var tvRecTimer: TextView
    private lateinit var tvZoomHud: TextView
    private lateinit var lensRailContainer: LinearLayout
    private lateinit var tvStatusHint: TextView
    private lateinit var btnClearLut: TextView
    private lateinit var stylePillContainer: LinearLayout
    private lateinit var tabPhoto: TextView
    private lateinit var tabVideo: TextView
    private lateinit var btnVideoProfile: TextView
    private lateinit var btnGallery: View
    private lateinit var ivGalleryThumb: ImageView
    private lateinit var tvGalleryPlaceholder: TextView
    private lateinit var btnEnhanceStudio: TextView
    private lateinit var btnShutter: View
    private lateinit var shutterInner: View
    private lateinit var btnCameraFlip: TextView
    private lateinit var tvBusyIndicator: TextView

    private lateinit var prefs: CameraPrefs
    private lateinit var proDial: ProDialController
    private lateinit var previewRenderer: PreviewGlRenderer
    private lateinit var cameraController: DualCameraController
    private lateinit var videoRecorder: VideoRecorderEngine
    private var hlg10Encoder: TenBitHlgVideoEncoder? = null
    private lateinit var gyroStabilizer: GyroStabilizer
    private val gpuDeveloper = OffscreenGpuDeveloper()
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
    private var lastRearLens: CameraLensInfo? = null
    private var isCameraOpenRequested = false
    private var activeSessionIsRaw = false
    private var activeSessionZsl = false
    private var activeSession50Mp = false
    private var orientationListener: OrientationEventListener? = null

    @Volatile private var activeStyle = ColorStyle.HASSELBLAD_HNCS
    @Volatile private var importedDcp: ImportedColorAsset.DcpProfile? = null
    @Volatile private var importedLut: Rgb3dLut? = null
    @Volatile private var rawCaptureMode = RawCaptureMode.MFSR_SUPER_RES
    @Volatile private var ultraHdrEnabled = true
    @Volatile private var saveDngEnabled = false
    @Volatile private var deviceOrientationDeg = 0

    private var flashMode = FlashMode.OFF
    private var stabilizationMode = StabilizationMode.HYBRID
    private var videoProfile = VideoColorProfile.GRADED_4K
    private var gridVisible = false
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
                    is ImportedColorAsset.DcpProfile -> {
                        importedDcp = asset
                        prefs.saveCustomDcp(asset)
                        toast("已永久保存 DCP: ${asset.name}")
                    }
                    is ImportedColorAsset.Lut3D -> {
                        importedLut = asset.lut
                        toast("已载入 LUT: ${asset.lut.name}")
                    }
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
                    prefs.saveCustomDcp(cloned)
                    runOnUiThread {
                        btnClearLut.visibility = View.VISIBLE
                        syncColorProfile()
                        toast("偷色成功并已永久保存 · ${cloned.name}")
                    }
                }.onFailure { runOnUiThread { toast("偷色失败: ${it.message}") } }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.colorMode = ActivityInfo.COLOR_MODE_HDR
        setContentView(R.layout.activity_main)

        prefs = CameraPrefs(this)
        activeStyle = prefs.activeStyle
        rawCaptureMode = prefs.captureMode
        stabilizationMode = prefs.stabilizationMode
        ultraHdrEnabled = prefs.ultraHdrEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        saveDngEnabled = prefs.saveDngEnabled
        gridVisible = prefs.gridVisible
        importedDcp = prefs.loadCustomDcp()

        bindViews()
        gridOverlay.visibility = if (gridVisible) View.VISIBLE else View.GONE
        btnClearLut.visibility = if (importedDcp != null) View.VISIBLE else View.GONE

        videoRecorder = VideoRecorderEngine(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) hlg10Encoder = TenBitHlgVideoEncoder(this)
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            triggerShutterAction()
            return true
        }
        return super.onKeyDown(keyCode, event)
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
        cameraPickerScroll = findViewById(R.id.cameraPickerScroll)
        cameraPickerPopup = findViewById(R.id.cameraPickerPopup)
        tvRecTimer = findViewById(R.id.tvRecTimer)
        tvZoomHud = findViewById(R.id.tvZoomHud)
        lensRailContainer = findViewById(R.id.lensRailContainer)
        tvStatusHint = findViewById(R.id.tvStatusHint)
        btnClearLut = findViewById(R.id.btnClearLut)
        stylePillContainer = findViewById(R.id.stylePillContainer)
        tabPhoto = findViewById(R.id.tabPhoto)
        tabVideo = findViewById(R.id.tabVideo)
        btnVideoProfile = findViewById(R.id.btnVideoProfile)
        btnGallery = findViewById(R.id.btnGallery)
        ivGalleryThumb = findViewById(R.id.ivGalleryThumb)
        tvGalleryPlaceholder = findViewById(R.id.tvGalleryPlaceholder)
        btnEnhanceStudio = findViewById(R.id.btnEnhanceStudio)
        btnShutter = findViewById(R.id.btnShutter)
        shutterInner = findViewById(R.id.shutterInner)
        btnCameraFlip = findViewById(R.id.btnCameraPicker)
        tvBusyIndicator = findViewById(R.id.tvBusyIndicator)
    }

    private fun setupCamera() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cameraController = DualCameraController(
            cameraManager = manager,
            backgroundHandler = cameraHandler,
            onCameraOpened = { lens, previewSize, isRaw, hwEisActive, zslActive, is50Mp ->
                previewRenderer.setCameraPreviewSize(previewSize, lens.sensorOrientation)
                previewRenderer.setSoftwareGyroEisEnabled(isVideoMode && stabilizationMode == StabilizationMode.HYBRID && !hwEisActive)
                runOnUiThread {
                    activeSessionIsRaw = isRaw; activeSessionZsl = zslActive; activeSession50Mp = is50Mp
                    refreshPipelineBadge()
                    btnFlash.visibility = if (lens.hasFlash) View.VISIBLE else View.GONE
                    btnCameraFlip.text = if (lens.isFront) "后摄 ↻" else "前摄 ↻"
                    proDial.bindLensTelemetry(lens, isRaw, is50Mp, isVideoMode)
                    rebuildLensRail()
                    refreshPopups()
                }
            },
            onPreviewIlluminantChanged = { w -> previewRenderer.setLiveIlluminantDayWeight(w) },
            onHlg10Fallback = {
                runOnUiThread {
                    if (isRecording && recordingUsingHlg10) {
                        isRecording = false; recordingUsingHlg10 = false
                        mainHandler.removeCallbacks(recTimerRunnable)
                        tvRecTimer.visibility = View.GONE
                        updateShutterAppearance()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            developHandler.post { hlg10Encoder?.stopAndDiscard() }
                        }
                    }
                }
            },
            onRawBurstReady = { snaps, zsl, nd, mfsr -> handleRawBurst(snaps, zsl, nd, mfsr) },
            onJpegFallbackReady = ::handleJpegFallback,
            onError = { msg ->
                isTriggeringShutter.set(false)
                mainHandler.removeCallbacks(shutterUnlockGuard)
                runOnUiThread { toast(msg) }
            }
        )
        detectedLenses = cameraController.detectAllLenses()
        activeLens = detectedLenses.firstOrNull { it.role == LensRole.MAIN } ?: detectedLenses.firstOrNull()
        lastRearLens = activeLens?.takeIf { !it.isFront }
    }

    private fun switchToLens(lens: CameraLensInfo) {
        if (isRecording) { toast("请先停止录像再切换镜头"); return }
        if (lens == activeLens) return
        activeLens = lens
        if (!lens.isFront) lastRearLens = lens
        proDial.resetManualFocus()
        glViewfinder.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        tryOpenActiveLens(forceReopen = true)
    }

    private fun rebuildLensRail() {
        lensRailContainer.removeAllViews()
        val cur = activeLens ?: return
        val group = if (cur.isFront) detectedLenses.filter { it.isFront } else detectedLenses.filter { !it.isFront }
        if (group.size <= 1) return

        val d = resources.displayMetrics.density
        for (lens in group) {
            val selected = (lens == cur)
            lensRailContainer.addView(TextView(this).apply {
                text = "${lens.displayTitle} ${lens.eq35mm}mm"
                textSize = 11.5f
                setPadding((11 * d).toInt(), (5 * d).toInt(), (11 * d).toInt(), (5 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins((4 * d).toInt(), 0, (4 * d).toInt(), 0) }
                setBackgroundResource(if (selected) R.drawable.bg_pill_active else R.drawable.bg_badge)
                setTextColor(ContextCompat.getColor(this@MainActivity, if (selected) R.color.text_primary else R.color.text_secondary))
                setOnClickListener { switchToLens(lens) }
            })
        }
    }

    private fun refreshPopups() {
        CameraMenuHelper.populateLensPicker(this, cameraPickerPopup, detectedLenses, activeLens) { lens ->
            cameraPickerScroll.visibility = View.GONE
            switchToLens(lens)
        }
        val items = listOf(
            MenuActionItem("拍摄引擎：${rawCaptureMode.label}", highlighted = rawCaptureMode != RawCaptureMode.SINGLE_RAW) {
                rawCaptureMode = rawCaptureMode.next()
                prefs.captureMode = rawCaptureMode
                cameraController.setZslEnabled(!isVideoMode && rawCaptureMode == RawCaptureMode.ZSL_INSTANT)
                refreshPipelineBadge()
                refreshPopups()
            },
            MenuActionItem(stabilizationMode.label, highlighted = stabilizationMode != StabilizationMode.OFF) {
                stabilizationMode = stabilizationMode.next()
                prefs.stabilizationMode = stabilizationMode
                cameraController.updateStabilizationMode(stabilizationMode) { hwEis ->
                    previewRenderer.setSoftwareGyroEisEnabled(isVideoMode && stabilizationMode == StabilizationMode.HYBRID && !hwEis)
                }
                refreshPopups()
            },
            MenuActionItem("Ultra HDR 发光照片：${if (ultraHdrEnabled) "开" else "关"}", highlighted = ultraHdrEnabled) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ultraHdrEnabled = !ultraHdrEnabled
                    prefs.ultraHdrEnabled = ultraHdrEnabled
                } else toast("Ultra HDR 需要 Android 14 及以上系统")
                refreshPopups()
            },
            MenuActionItem("同时保存 DNG 原片：${if (saveDngEnabled) "开" else "关"}", highlighted = saveDngEnabled) {
                saveDngEnabled = !saveDngEnabled; prefs.saveDngEnabled = saveDngEnabled; refreshPopups()
            },
            MenuActionItem("三分线网格 + 水平仪：${if (gridVisible) "开" else "关"}", highlighted = gridVisible) {
                gridVisible = !gridVisible; prefs.gridVisible = gridVisible
                gridOverlay.visibility = if (gridVisible) View.VISIBLE else View.GONE
                refreshPopups()
            },
            MenuActionItem("一键偷色（永久保存）", highlighted = true) {
                moreMenuScroll.visibility = View.GONE; cloneColorLauncher.launch(arrayOf("image/*"))
            },
            MenuActionItem("导入外部色彩 (.dcp/.cube/.png)") {
                moreMenuScroll.visibility = View.GONE; profilePickerLauncher.launch(arrayOf("*/*"))
            },
            MenuActionItem("iQOO 硬件与镜头体检报告") {
                moreMenuScroll.visibility = View.GONE; ProDialController.showHardwareDiagnostics(this, detectedLenses)
            }
        )
        CameraMenuHelper.populateMenu(this, moreMenuContainer, items)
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
                val next = cameraController.updateZoomRatio(cameraController.currentZoom() * d.scaleFactor)
                tvZoomHud.text = String.format(Locale.US, "%.1fx", next)
                tvZoomHud.visibility = View.VISIBLE
                mainHandler.removeCallbacks(hideZoomHudRunnable)
                mainHandler.postDelayed(hideZoomHudRunnable, 750L)
                return true
            }
            override fun onScaleEnd(d: ScaleGestureDetector) { mainHandler.postDelayed({ isPinching = false }, 180L) }
        })

        glViewfinder.setOnTouchListener { v, ev ->
            scaleDetector.onTouchEvent(ev)
            if (ev.action == MotionEvent.ACTION_UP && !isPinching && ev.pointerCount == 1) {
                if (cameraPickerScroll.visibility == View.VISIBLE || moreMenuScroll.visibility == View.VISIBLE) {
                    cameraPickerScroll.visibility = View.GONE; moreMenuScroll.visibility = View.GONE
                } else if (v.width > 0 && v.height > 0) {
                    val fx = (ev.x / v.width).coerceIn(0.05f, 0.95f)
                    val fy = (ev.y / v.height).coerceIn(0.05f, 0.95f)
                    cameraController.focusAt(fx, fy)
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
                    importedDcp = null; prefs.useCustomDcpOnStart = false
                    activeStyle = style; prefs.activeStyle = style
                    if (importedLut == null) btnClearLut.visibility = View.GONE
                    syncColorProfile()
                }
            }
            styleButtons.add(pill); stylePillContainer.addView(pill)
        }
        refreshStylePills(); updateStatusHint(); refreshPopups(); rebuildLensRail()

        tvPipelineBadge.setOnClickListener {
            moreMenuScroll.visibility = View.GONE
            cameraPickerScroll.visibility = if (cameraPickerScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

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
            cameraPickerScroll.visibility = View.GONE; refreshPopups()
            moreMenuScroll.visibility = if (moreMenuScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        btnClearLut.setOnClickListener {
            importedDcp = null; importedLut = null; prefs.clearCustomDcp()
            btnClearLut.visibility = View.GONE; syncColorProfile()
        }
        tabPhoto.setOnClickListener { if (!isRecording) setCaptureMode(video = false) }
        tabVideo.setOnClickListener { if (!isRecording) setCaptureMode(video = true) }

        btnVideoProfile.setOnClickListener {
            if (isRecording) { toast("请先停止录像"); return@setOnClickListener }
            var next = videoProfile.next()
            if (next == VideoColorProfile.HLG10_HDR && (activeLens?.supportsHlg10 != true || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)) next = VideoColorProfile.APV_MASTER
            if (next == VideoColorProfile.APV_MASTER && (Build.VERSION.SDK_INT < 36 || !TenBitHlgVideoEncoder.isApvHardwareEncoderAvailable())) {
                toast("系统未开放 APV 编码器，已切至 Cinema Log"); next = VideoColorProfile.CINEMA_LOG
            }
            videoProfile = next; btnVideoProfile.text = videoProfile.label; refreshPipelineBadge()
        }

        btnCameraFlip.setOnClickListener {
            moreMenuScroll.visibility = View.GONE; cameraPickerScroll.visibility = View.GONE
            val cur = activeLens ?: return@setOnClickListener
            val target = if (cur.isFront) {
                lastRearLens ?: detectedLenses.firstOrNull { !it.isFront }
            } else {
                detectedLenses.firstOrNull { it.isFront }
            }
            if (target != null) switchToLens(target) else toast("未找到可切换的镜头")
        }
        btnCameraFlip.setOnLongClickListener {
            moreMenuScroll.visibility = View.GONE
            cameraPickerScroll.visibility = View.VISIBLE
            true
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
        btnEnhanceStudio.setOnClickListener {
            runCatching { startActivity(Intent(this, EnhanceStudioActivity::class.java)) }
        }
        btnShutter.setOnClickListener { triggerShutterAction() }
    }

    private fun triggerShutterAction() {
        cameraPickerScroll.visibility = View.GONE; moreMenuScroll.visibility = View.GONE
        btnShutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (isVideoMode) {
            if (isRecording) stopVideoRecording() else requestStartVideoRecording()
        } else {
            if (pendingDevJobs.get() >= 3) { toast("后台队列已满，请稍候"); return }
            if (!isTriggeringShutter.compareAndSet(false, true)) return
            shutterFlash.alpha = 0.40f; shutterFlash.animate().alpha(0f).setDuration(110).start()
            mainHandler.removeCallbacks(shutterUnlockGuard); mainHandler.postDelayed(shutterUnlockGuard, if (rawCaptureMode == RawCaptureMode.ELECTRONIC_ND) 5500L else 4200L)
            val lens = activeLens
            val rot = if (lens != null) computePhotoRotation(lens.sensorOrientation, lens.isFront, deviceOrientationDeg) else 90
            cameraController.capturePhoto(rawCaptureMode, rot)
        }
    }

    private fun refreshPipelineBadge() {
        val lens = activeLens ?: return
        val modeTag = when {
            isVideoMode -> videoProfile.label
            activeSession50Mp -> "${lens.fullSensorMp}MP 全像素"
            activeSessionIsRaw && activeSessionZsl -> "ZSL RAW"
            activeSessionIsRaw -> rawCaptureMode.label
            else -> "纯净模式"
        }
        tvPipelineBadge.text = "${lens.displayTitle} ${lens.eq35mm}mm f/${String.format(Locale.US, "%.1f", lens.aperture)} · $modeTag ▾"
    }

    private fun setCaptureMode(video: Boolean) {
        if (isVideoMode == video) return
        isVideoMode = video
        tabPhoto.setTextColor(ContextCompat.getColor(this, if (!video) R.color.accent_hasselblad else R.color.text_secondary))
        tabVideo.setTextColor(ContextCompat.getColor(this, if (video) R.color.accent_hasselblad else R.color.text_secondary))
        btnVideoProfile.visibility = if (video) View.VISIBLE else View.GONE
        cameraController.setVideoMode(video) { hwEis -> previewRenderer.setSoftwareGyroEisEnabled(video && stabilizationMode == StabilizationMode.HYBRID && !hwEis) }
        if (video && activeSession50Mp) cameraController.setFullResolution50Mp(false)
        else if (!video && proDial.fullRes50MpEnabled) cameraController.setFullResolution50Mp(true)
        cameraController.setZslEnabled(!video && rawCaptureMode == RawCaptureMode.ZSL_INSTANT)
        activeLens?.let { proDial.bindLensTelemetry(it, activeSessionIsRaw, activeSession50Mp && !video, video) }
        refreshPipelineBadge()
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
            }.onFailure { recordingUsingHlg10 = false; hlg10Encoder?.stopAndDiscard(); startGlVideoRecording(withAudio, false) }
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
        val thumb = runCatching {
            val mmr = MediaMetadataRetriever()
            try { mmr.setDataSource(file.absolutePath); mmr.getFrameAtTime(0) } finally { runCatching { mmr.release() } }
        }.getOrNull()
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
        tvStatusHint.text = (importedDcp?.let { "自定义色彩: ${it.name}" } ?: activeStyle.subtitle) + (importedLut?.let { " + ${it.name}" } ?: "")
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

    private fun handleRawBurst(frames: List<RawFrameSnapshot>, fromZsl: Boolean, isElectronicNd: Boolean, isMfsrMode: Boolean) {
        isTriggeringShutter.set(false); mainHandler.removeCallbacks(shutterUnlockGuard)
        pendingDevJobs.incrementAndGet(); updateQueueBadge()

        val profile = buildActiveProfile(); val label = importedDcp?.name ?: activeStyle.displayName
        val saveDng = saveDngEnabled; val devDeg = deviceOrientationDeg; val ev = proDial.currentEv
        val useUltraHdr = ultraHdrEnabled; val stab = stabilizationMode

        developHandler.post {
            try {
                val ordered = if (stab != StabilizationMode.OFF) gyroStabilizer.promoteSteadiestFrameFirst(frames) else frames
                val ref = ordered.first()
                val rot = computePhotoRotation(ref.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, ref.isFront, devDeg)
                if (saveDng) runCatching { PhotoStorage.saveDngBufferToGallery(this, ref.characteristics, ref.captureResult, ref.bayerBuffer, ref.width, ref.height, rot) }

                val params = SensorColorMath.extractParams(ref.characteristics, ref.captureResult)
                val dev = gpuDeveloper.developRawBurst(
                    ordered, params, profile, ev, ref.zoomRatio, rot, isElectronicNd, useUltraHdr, isMfsrMode
                )
                PhotoSessionCache.store(dev.bitmap, profile.label)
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
                    if (dev.appliedRadialCa) append(" · 消色差")
                    if (dev.hasUltraHdrGainmap) append(" · UltraHDR")
                    if (saveDng) append(" +DNG")
                }
                finishJob("已保存 · $label$tags", uri, thumb)
            } catch (e: Exception) {
                finishJob("RAW 显影出错: ${e.message}")
            }
        }
    }

    private fun handleJpegFallback(bytes: ByteArray, lens: CameraLensInfo) {
        isTriggeringShutter.set(false); mainHandler.removeCallbacks(shutterUnlockGuard)
        pendingDevJobs.incrementAndGet(); updateQueueBadge()

        val profile = buildActiveProfile(); val label = importedDcp?.name ?: activeStyle.displayName
        developHandler.post {
            try {
                val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("图像解码失败")
                val exifRot = runCatching { ExifInterface(ByteArrayInputStream(bytes)).rotationDegrees }.getOrDefault(0)
                val dev = gpuDeveloper.stylizeBitmap(src, profile, exifRot)
                src.recycle()
                PhotoSessionCache.store(dev.bitmap, profile.label)
                val saveRot = if (dev.alreadyRotatedUpright) 0 else exifRot
                val uri = PhotoStorage.saveJpegToGallery(this, dev.bitmap, saveRot, profile.label)
                val thumb = makeSmallThumb(dev.bitmap, saveRot)
                val mpActual = ((dev.bitmap.width.toLong() * dev.bitmap.height.toLong()) / 1_000_000.0).roundToInt()
                dev.bitmap.recycle()
                finishJob("已保存 · $label · ${mpActual}MP", uri, thumb)
            } catch (e: Exception) {
                finishJob("保存失败: ${e.message}")
            }
        }
    }

    private fun finishJob(msg: String, uri: Uri? = null, thumb: Bitmap? = null) {
        pendingDevJobs.decrementAndGet().coerceAtLeast(0); updateQueueBadge()
        runOnUiThread {
            if (uri != null) updateGalleryThumb(uri, false, thumb)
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
        mainHandler.removeCallbacksAndMessages(null); gyroStabilizer.stop()
        cameraController.close(); previewRenderer.release()
        developHandler.post {
            videoRecorder.stopAndDiscard()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) hlg10Encoder?.stopAndDiscard()
            gpuDeveloper.release()
        }
        cameraThread.quitSafely(); developThread.quitSafely(); super.onDestroy()
    }
}
