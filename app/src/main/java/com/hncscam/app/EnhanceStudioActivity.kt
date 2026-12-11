package com.hncscam.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.MotionEvent
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.hncscam.app.ai.LiteRtNpuEngine
import com.hncscam.app.ai.NpuResidualMap
import com.hncscam.app.gl.OffscreenGpuDeveloper
import com.hncscam.app.nativecore.HncsNativeCore
import com.hncscam.app.storage.PhotoSessionCache
import com.hncscam.app.storage.PhotoStorage
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class EnhanceStudioActivity : AppCompatActivity() {

    private lateinit var ivPreview: ImageView
    private lateinit var tvBadge: TextView
    private lateinit var btnToggle200: TextView
    private lateinit var btnBack: TextView
    private lateinit var btnPickPhoto: TextView
    private lateinit var btnSave: TextView
    private lateinit var tvTelemetry: TextView
    private lateinit var tvDenoiseLabel: TextView
    private lateinit var seekDenoise: SeekBar
    private lateinit var tvCaLabel: TextView
    private lateinit var seekCa: SeekBar
    private lateinit var tvDetailLabel: TextView
    private lateinit var seekDetail: SeekBar
    private lateinit var btnToggleSr2x: TextView

    private var fullPhoto: Bitmap? = null
    private var ownsFullPhoto = false
    private var previewBase: Bitmap? = null
    private var previewSr2x: Bitmap? = null
    private var currentPreviewBmp: Bitmap? = null

    private lateinit var npuEngine: LiteRtNpuEngine
    private val gpu = OffscreenGpuDeveloper()
    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler

    @Volatile private var npuResidual: NpuResidualMap? = null
    @Volatile private var caRadialRB = floatArrayOf(0f, 0f)
    @Volatile private var activeStyleTag = "HNCS"
    private var denoiseAmount = 0.55f
    private var caAmount = 0.85f
    private var detailBoost = 0.12f
    private var sr2xEnabled = false

    private var isZoomed200 = false
    private var showingOriginal = false
    private var panX = 0f
    private var panY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downX = 0f
    private var downY = 0f
    private val uiHandler = Handler(Looper.getMainLooper())
    private val longPressCompare = Runnable {
        showingOriginal = true
        updateDisplayedBitmap()
    }

    private val pickPhotoLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            if (fullPhoto == null) finish()
            return@registerForActivityResult
        }
        loadPhotoFromGallery(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_enhance)
        bindViews()

        npuEngine = LiteRtNpuEngine(this)
        workerThread = HandlerThread("PsEnhanceThread").apply { start() }
        workerHandler = Handler(workerThread.looper)

        setupControls()

        val cached = PhotoSessionCache.obtainOwnedCopy()
        if (cached != null) {
            activeStyleTag = cached.second
            attachSourceBitmap(cached.first, ownsBitmap = true)
        } else {
            tvTelemetry.text = "请从相册选择一张照片进行 PS 光学增强..."
            pickPhotoLauncher.launch(arrayOf("image/*"))
        }
    }

    private fun bindViews() {
        ivPreview = findViewById(R.id.ivEnhancePreview)
        tvBadge = findViewById(R.id.tvEnhanceBadge)
        btnToggle200 = findViewById(R.id.btnToggle200Zoom)
        btnBack = findViewById(R.id.btnEnhanceBack)
        btnPickPhoto = findViewById(R.id.btnPickGalleryPhoto)
        btnSave = findViewById(R.id.btnEnhanceSave)
        tvTelemetry = findViewById(R.id.tvEnhanceTelemetry)
        tvDenoiseLabel = findViewById(R.id.tvDenoiseLabel)
        seekDenoise = findViewById(R.id.seekDenoise)
        tvCaLabel = findViewById(R.id.tvCaLabel)
        seekCa = findViewById(R.id.seekCa)
        tvDetailLabel = findViewById(R.id.tvDetailLabel)
        seekDetail = findViewById(R.id.seekDetail)
        btnToggleSr2x = findViewById(R.id.btnToggleSr2x)
    }

    private fun loadPhotoFromGallery(uri: Uri) {
        tvTelemetry.text = "正在载入相册照片..."
        workerHandler.post {
            runCatching {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("无法读取照片")
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val maxEdge = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
                val sample = (maxEdge / 3200).coerceAtLeast(1)
                var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?: error("无法解码图片")
                val rot = runCatching { ExifInterface(ByteArrayInputStream(bytes)).rotationDegrees }.getOrDefault(0)
                if (rot != 0) {
                    val m = Matrix().apply { postRotate(rot.toFloat()) }
                    val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    bmp.recycle()
                    bmp = rotated
                }
                bmp
            }.onSuccess { loaded ->
                runOnUiThread {
                    if (isDestroyed || isFinishing) { loaded.recycle(); return@runOnUiThread }
                    activeStyleTag = "GALLERY"
                    attachSourceBitmap(loaded, ownsBitmap = true)
                }
            }.onFailure { e ->
                runOnUiThread { Toast.makeText(this, "载入失败: ${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun attachSourceBitmap(src: Bitmap, ownsBitmap: Boolean) {
        workerHandler.removeCallbacksAndMessages(null)
        val oldFull = if (ownsFullPhoto) fullPhoto else null
        val oldPrev = previewBase
        val oldSr = previewSr2x
        val oldCur = currentPreviewBmp

        fullPhoto = src
        ownsFullPhoto = ownsBitmap
        sr2xEnabled = false
        previewSr2x = null
        currentPreviewBmp = null
        npuResidual = null
        caRadialRB = floatArrayOf(0f, 0f)
        panX = 0f; panY = 0f
        refreshSrButton()

        val scale = (1080f / maxOf(src.width, src.height)).coerceAtMost(1f)
        val pBase = Bitmap.createScaledBitmap(
            src,
            (src.width * scale).toInt().coerceAtLeast(128),
            (src.height * scale).toInt().coerceAtLeast(128),
            true
        )
        previewBase = pBase

        ivPreview.post {
            ivPreview.setImageBitmap(pBase)
            applyImageMatrix(pBase)
        }

        workerHandler.post {
            if (oldFull != null && oldFull !== src && !oldFull.isRecycled) oldFull.recycle()
            if (oldPrev != null && oldPrev !== pBase && !oldPrev.isRecycled) oldPrev.recycle()
            if (oldSr != null && !oldSr.isRecycled) oldSr.recycle()
            if (oldCur != null && !oldCur.isRecycled) oldCur.recycle()
        }

        runInitialRustAndNpuAnalysis(pBase)
    }

    private fun runInitialRustAndNpuAnalysis(pBase: Bitmap) {
        tvTelemetry.text = "正在运行 Rust 径向色差检测 + Hexagon NPU 降噪分析..."
        workerHandler.post {
            if (pBase.isRecycled) return@post
            val caScale = (240f / maxOf(pBase.width, pBase.height)).coerceAtMost(1f)
            val cw = (pBase.width * caScale).toInt().coerceAtLeast(48)
            val ch = (pBase.height * caScale).toInt().coerceAtLeast(48)
            val caBmp = Bitmap.createScaledBitmap(pBase, cw, ch, true)
            val caPx = IntArray(cw * ch)
            caBmp.getPixels(caPx, 0, cw, 0, 0, cw, ch)
            if (caBmp !== pBase) caBmp.recycle()

            val estCa = if (HncsNativeCore.isLoaded) {
                HncsNativeCore.nativeEstimateRadialCaArgb(caPx, cw, ch) ?: floatArrayOf(0f, 0f)
            } else floatArrayOf(0f, 0f)
            caRadialRB = estCa

            val res = npuEngine.computeDenoiseResidual(pBase, 0.042f)
            npuResidual = res

            val backend = res?.backendName ?: "GPU"
            val caNote = if (abs(estCa[0]) > 1e-4f || abs(estCa[1]) > 1e-4f) {
                String.format(Locale.US, "Rust径向色差 R%+.2f%% B%+.2f%%", estCa[0] * 100f, estCa[1] * 100f)
            } else "边角纯净 · 紫/绿去边待命"

            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                tvTelemetry.text = "$backend 神经降噪就绪 · $caNote"
                schedulePreviewRender()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        btnBack.setOnClickListener { finish() }
        btnPickPhoto.setOnClickListener { pickPhotoLauncher.launch(arrayOf("image/*")) }

        btnToggle200.setOnClickListener {
            isZoomed200 = !isZoomed200
            panX = 0f; panY = 0f
            btnToggle200.text = if (isZoomed200) "1× 全图" else "200% 细节"
            updateDisplayedBitmap()
        }

        ivPreview.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y
                    lastTouchX = ev.x; lastTouchY = ev.y
                    uiHandler.postDelayed(longPressCompare, 180L)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(ev.x - downX) + abs(ev.y - downY) > 14f) uiHandler.removeCallbacks(longPressCompare)
                    if (isZoomed200 && !showingOriginal) {
                        panX += (ev.x - lastTouchX)
                        panY += (ev.y - lastTouchY)
                        lastTouchX = ev.x; lastTouchY = ev.y
                        updateDisplayedBitmap()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(longPressCompare)
                    if (showingOriginal) { showingOriginal = false; updateDisplayedBitmap() }
                }
            }
            true
        }

        seekDenoise.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                denoiseAmount = p / 100f; tvDenoiseLabel.text = "AI 降噪 $p"; schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekCa.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                caAmount = p / 100f; tvCaLabel.text = "消色差 $p"; schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekDetail.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                detailBoost = (p / 100f) * 0.35f; tvDetailLabel.text = "原始细节 $p"; schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnToggleSr2x.setOnClickListener {
            val pBase = previewBase ?: return@setOnClickListener
            val fPhoto = fullPhoto ?: return@setOnClickListener
            sr2xEnabled = !sr2xEnabled
            refreshSrButton()
            if (sr2xEnabled && previewSr2x == null) {
                tvTelemetry.text = "正在调用 Hexagon NPU 运行 2× 非生成式超分辨率..."
                workerHandler.post {
                    val res = npuEngine.upscale2xSuperRes(pBase, maxOutEdge = 2160)
                    previewSr2x = res?.first
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        if (res != null) {
                            tvTelemetry.text = "${res.second} 2× 超分就绪 (${fPhoto.width * 2}×${fPhoto.height * 2} 导出)"
                            isZoomed200 = true
                            btnToggle200.text = "1× 全图"
                            schedulePreviewRender()
                        } else {
                            sr2xEnabled = false; refreshSrButton()
                            Toast.makeText(this, "NPU 2× 超分初始化失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } else {
                schedulePreviewRender()
            }
        }

        btnSave.setOnClickListener {
            val fPhoto = fullPhoto ?: run {
                Toast.makeText(this, "请先选择一张照片", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnSave.isEnabled = false
            btnSave.text = "导出中..."
            val dAmt = denoiseAmount; val cAmt = caAmount; val dBoost = detailBoost
            val wantSr = sr2xEnabled

            workerHandler.post {
                // Read caRadialRB & npuResidual on workerHandler so initial analysis is guaranteed complete!
                val ca = caRadialRB.copyOf()
                runCatching {
                    var out = gpu.renderPsEnhance(fPhoto, npuResidual, ca, cAmt, dAmt, dBoost)
                    var srTag = ""
                    if (wantSr) {
                        runOnUiThread { tvTelemetry.text = "正在导出满像素 NPU 2× 超分成片..." }
                        val srRes = npuEngine.upscale2xSuperRes(out, maxOutEdge = 6400)
                        if (srRes != null) { out.recycle(); out = srRes.first; srTag = "_SR2X" }
                    }
                    val mp = ((out.width.toLong() * out.height.toLong()) / 1_000_000.0).roundToInt()
                    PhotoStorage.saveJpegToGallery(this, out, 0, "${activeStyleTag}_PS$srTag")
                    out.recycle()
                    Pair(mp, srTag.isNotEmpty())
                }.onSuccess { (mp, didSr) ->
                    runOnUiThread {
                        val tag = if (didSr) " (2×超分 ${mp}MP)" else " (${mp}MP)"
                        Toast.makeText(this, "PS 增强成片已保存至相册$tag", Toast.LENGTH_LONG).show()
                        finish()
                    }
                }.onFailure { e ->
                    runOnUiThread {
                        btnSave.isEnabled = true; btnSave.text = "导出"
                        Toast.makeText(this, "导出失败: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun refreshSrButton() {
        btnToggleSr2x.setBackgroundResource(if (sr2xEnabled) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
        btnToggleSr2x.text = if (sr2xEnabled) "NPU 2× 超分辨率（4倍像素）：开" else "NPU 2× 超分辨率（4倍像素）：关"
        btnToggleSr2x.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
    }

    private val renderRunnable = Runnable {
        val base = previewBase ?: return@Runnable
        val src = if (sr2xEnabled && previewSr2x != null) previewSr2x!! else base
        if (src.isRecycled) return@Runnable
        val bmp = runCatching {
            gpu.renderPsEnhance(src, npuResidual, caRadialRB, caAmount, denoiseAmount, detailBoost)
        }.getOrNull() ?: return@Runnable
        runOnUiThread {
            if (isDestroyed || isFinishing) { bmp.recycle(); return@runOnUiThread }
            val old = currentPreviewBmp
            currentPreviewBmp = bmp
            updateDisplayedBitmap()
            if (old != null && !old.isRecycled) old.recycle()
        }
    }

    private fun schedulePreviewRender() {
        workerHandler.removeCallbacks(renderRunnable)
        workerHandler.post(renderRunnable)
    }

    private fun updateDisplayedBitmap() {
        val base = previewBase ?: return
        val bmp = if (showingOriginal) base else (currentPreviewBmp ?: base)
        if (bmp.isRecycled) return
        tvBadge.text = when {
            showingOriginal -> "原图 (Before)"
            sr2xEnabled -> "2×超分增强后 · 长按对比原图"
            else -> "增强后 · 长按对比原图"
        }
        ivPreview.setImageBitmap(bmp)
        applyImageMatrix(bmp)
    }

    private fun applyImageMatrix(bmp: Bitmap) {
        val vw = ivPreview.width.toFloat(); val vh = ivPreview.height.toFloat()
        if (vw <= 1f || vh <= 1f) return
        val bw = bmp.width.toFloat(); val bh = bmp.height.toFloat()
        val fitScale = minOf(vw / bw, vh / bh)
        val totalScale = if (isZoomed200) fitScale * 2.6f else fitScale
        val scaledW = bw * totalScale; val scaledH = bh * totalScale
        val maxPanX = ((scaledW - vw) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((scaledH - vh) * 0.5f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
        ivPreview.imageMatrix = Matrix().apply {
            postScale(totalScale, totalScale)
            postTranslate((vw - scaledW) * 0.5f + panX, (vh - scaledH) * 0.5f + panY)
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        workerHandler.removeCallbacksAndMessages(null)
        val fullCopy = if (ownsFullPhoto) fullPhoto else null
        val baseCopy = previewBase
        val srCopy = previewSr2x
        previewBase = null; previewSr2x = null
        workerHandler.post {
            gpu.release()
            npuEngine.release()
            if (fullCopy != null && !fullCopy.isRecycled) fullCopy.recycle()
            if (baseCopy != null && !baseCopy.isRecycled) baseCopy.recycle()
            if (srCopy != null && !srCopy.isRecycled) srCopy.recycle()
        }
        workerThread.quitSafely()
        super.onDestroy()
    }
}
