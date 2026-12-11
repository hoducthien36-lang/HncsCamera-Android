package com.hncscam.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.MotionEvent
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hncscam.app.ai.LiteRtNpuEngine
import com.hncscam.app.ai.NpuResidualMap
import com.hncscam.app.ai.RefocusSessionCache
import com.hncscam.app.gl.OffscreenGpuDeveloper
import com.hncscam.app.nativecore.HncsNativeCore
import com.hncscam.app.storage.PhotoStorage
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * PS / Adobe Camera Raw "Enhance" Studio:
 *  - Rust blind radial Lateral Chromatic Aberration estimation + GPU sub-pixel alignment & defringing
 *  - Hexagon NPU AI Denoise (0..100 slider: 100% chroma clean + controllable luma smoothness)
 *  - Hexagon NPU 2x Non-Generative Super-Resolution (Conv2D + DepthToSpace(2), 4x total pixels)
 *  - Interactive 200% Detail Loupe + Drag-to-Pan + Press-and-Hold Original Comparison!
 */
class EnhanceStudioActivity : AppCompatActivity() {

    private lateinit var ivPreview: ImageView
    private lateinit var tvBadge: TextView
    private lateinit var btnToggle200: TextView
    private lateinit var btnBack: TextView
    private lateinit var btnJumpRefocus: TextView
    private lateinit var btnSave: TextView
    private lateinit var tvTelemetry: TextView
    private lateinit var tvDenoiseLabel: TextView
    private lateinit var seekDenoise: SeekBar
    private lateinit var tvCaLabel: TextView
    private lateinit var seekCa: SeekBar
    private lateinit var tvDetailLabel: TextView
    private lateinit var seekDetail: SeekBar
    private lateinit var btnToggleSr2x: TextView

    private lateinit var fullPhoto: Bitmap
    private lateinit var previewBase: Bitmap
    private var previewSr2x: Bitmap? = null
    private var currentPreviewBmp: Bitmap? = null

    private lateinit var npuEngine: LiteRtNpuEngine
    private val gpu = OffscreenGpuDeveloper()
    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler

    private var npuResidual: NpuResidualMap? = null
    private var caRadialRB = floatArrayOf(0f, 0f)
    private var denoiseAmount = 0.55f
    private var caAmount = 0.85f
    private var detailBoost = 0.12f
    private var sr2xEnabled = false

    // Interactive 200% Loupe & Before/After state
    private var isZoomed200 = false
    private var showingOriginal = false
    private var panX = 0f
    private var panY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downX = 0f
    private var downY = 0f
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val longPressCompare = Runnable {
        showingOriginal = true
        updateDisplayedBitmap()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val photo = RefocusSessionCache.latestPhoto
        if (photo == null || photo.isRecycled) {
            Toast.makeText(this, "请先拍一张照片再进入 PS 增强暗房", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        fullPhoto = photo
        val scale = (1080f / maxOf(fullPhoto.width, fullPhoto.height)).coerceAtMost(1f)
        previewBase = Bitmap.createScaledBitmap(
            fullPhoto,
            (fullPhoto.width * scale).toInt().coerceAtLeast(128),
            (fullPhoto.height * scale).toInt().coerceAtLeast(128),
            true
        )

        setContentView(R.layout.activity_enhance)
        bindViews()

        npuEngine = LiteRtNpuEngine(this)
        workerThread = HandlerThread("PsEnhanceThread").apply { start() }
        workerHandler = Handler(workerThread.looper)

        setupControls()
        ivPreview.post {
            ivPreview.setImageBitmap(previewBase)
            applyImageMatrix(previewBase)
        }
        runInitialRustAndNpuAnalysis()
    }

    private fun bindViews() {
        ivPreview = findViewById(R.id.ivEnhancePreview)
        tvBadge = findViewById(R.id.tvEnhanceBadge)
        btnToggle200 = findViewById(R.id.btnToggle200Zoom)
        btnBack = findViewById(R.id.btnEnhanceBack)
        btnJumpRefocus = findViewById(R.id.btnJumpRefocus)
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

    private fun runInitialRustAndNpuAnalysis() {
        workerHandler.post {
            // 1. Rust Blind Radial Lateral CA Estimation (~1.2ms!)
            val caScale = (240f / maxOf(previewBase.width, previewBase.height)).coerceAtMost(1f)
            val cw = (previewBase.width * caScale).toInt().coerceAtLeast(48)
            val ch = (previewBase.height * caScale).toInt().coerceAtLeast(48)
            val caBmp = Bitmap.createScaledBitmap(previewBase, cw, ch, true)
            val caPx = IntArray(cw * ch)
            caBmp.getPixels(caPx, 0, cw, 0, 0, cw, ch)
            if (caBmp !== previewBase) caBmp.recycle()

            val estCa = if (HncsNativeCore.isLoaded) {
                HncsNativeCore.nativeEstimateRadialCaArgb(caPx, cw, ch) ?: floatArrayOf(0f, 0f)
            } else floatArrayOf(0f, 0f)
            caRadialRB = estCa

            // 2. Hexagon NPU FFDNet Denoise Residual (~50ms on SM8850!)
            val res = npuEngine.computeDenoiseResidual(previewBase, 0.042f)
            npuResidual = res

            val backend = res?.backendName ?: "GPU"
            val caNote = if (abs(estCa[0]) > 1e-4f || abs(estCa[1]) > 1e-4f) {
                String.format(Locale.US, "Rust径向色差 R%+.2f%% B%+.2f%%", estCa[0] * 100f, estCa[1] * 100f)
            } else "镜头边角纯净 · 紫/绿去边待命"

            runOnUiThread {
                tvTelemetry.text = "$backend 神经降噪就绪 · $caNote"
                schedulePreviewRender()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        btnBack.setOnClickListener { finish() }

        btnJumpRefocus.setOnClickListener {
            if (RefocusSessionCache.latestDepth != null) {
                runCatching { startActivity(Intent(this, RefocusStudioActivity::class.java)) }
                finish()
            } else {
                Toast.makeText(this, "当前照片无 3D 深度图", Toast.LENGTH_SHORT).show()
            }
        }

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
                    val dist = abs(ev.x - downX) + abs(ev.y - downY)
                    if (dist > 14f) uiHandler.removeCallbacks(longPressCompare)
                    if (isZoomed200 && !showingOriginal) {
                        panX += (ev.x - lastTouchX)
                        panY += (ev.y - lastTouchY)
                        lastTouchX = ev.x; lastTouchY = ev.y
                        updateDisplayedBitmap()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(longPressCompare)
                    if (showingOriginal) {
                        showingOriginal = false
                        updateDisplayedBitmap()
                    }
                }
            }
            true
        }

        seekDenoise.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                denoiseAmount = p / 100f
                tvDenoiseLabel.text = "AI 降噪 $p"
                schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekCa.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                caAmount = p / 100f
                tvCaLabel.text = "消色差 $p"
                schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekDetail.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                detailBoost = (p / 100f) * 0.35f
                tvDetailLabel.text = "原始细节 $p"
                schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnToggleSr2x.setOnClickListener {
            sr2xEnabled = !sr2xEnabled
            refreshSrButton()
            if (sr2xEnabled && previewSr2x == null) {
                tvTelemetry.text = "正在调用 Hexagon NPU 运行 2× 非生成式超分辨率..."
                workerHandler.post {
                    val res = npuEngine.upscale2xSuperRes(previewBase, maxOutEdge = 2160)
                    previewSr2x = res?.first
                    runOnUiThread {
                        if (res != null) {
                            tvTelemetry.text = "${res.second} 2× 超分就绪 (${fullPhoto.width * 2}×${fullPhoto.height * 2} 导出)"
                            isZoomed200 = true
                            btnToggle200.text = "1× 全图"
                            schedulePreviewRender()
                        } else {
                            sr2xEnabled = false
                            refreshSrButton()
                            Toast.makeText(this, "NPU 2× 超分初始化失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } else {
                schedulePreviewRender()
            }
        }

        btnSave.setOnClickListener {
            btnSave.isEnabled = false
            btnSave.text = "导出中..."
            val dAmt = denoiseAmount; val cAmt = caAmount; val dBoost = detailBoost
            val wantSr = sr2xEnabled; val ca = caRadialRB.copyOf()

            workerHandler.post {
                runCatching {
                    // Step 1: Apply full-res PS Enhance (Radial CA + Defringe + NPU Denoise + Raw Details)
                    var out = gpu.renderPsEnhance(fullPhoto, npuResidual, ca, cAmt, dAmt, dBoost)
                    var srTag = ""
                    // Step 2: Optional 2x NPU Restoration Super-Resolution (quadruples pixel count!)
                    if (wantSr) {
                        runOnUiThread { tvTelemetry.text = "正在导出满像素 NPU 2× 超分成片..." }
                        val srRes = npuEngine.upscale2xSuperRes(out, maxOutEdge = 6400)
                        if (srRes != null) {
                            out.recycle()
                            out = srRes.first
                            srTag = "_SR2X"
                        }
                    }
                    val mp = ((out.width.toLong() * out.height.toLong()) / 1_000_000.0).roundToInt()
                    PhotoStorage.saveJpegToGallery(this, out, 0, "${RefocusSessionCache.latestStyleTag}_PS$srTag")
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
                        btnSave.isEnabled = true
                        btnSave.text = "导出"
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
        val src = if (sr2xEnabled && previewSr2x != null) previewSr2x!! else previewBase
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
        val bmp = if (showingOriginal) previewBase else (currentPreviewBmp ?: previewBase)
        tvBadge.text = when {
            showingOriginal -> "原图 (Before)"
            sr2xEnabled -> "2×超分增强后 · 长按对比原图"
            else -> "增强后 · 长按对比原图"
        }
        ivPreview.setImageBitmap(bmp)
        applyImageMatrix(bmp)
    }

    private fun applyImageMatrix(bmp: Bitmap) {
        val vw = ivPreview.width.toFloat()
        val vh = ivPreview.height.toFloat()
        if (vw <= 1f || vh <= 1f) return
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()

        val fitScale = minOf(vw / bw, vh / bh)
        val totalScale = if (isZoomed200) fitScale * 2.6f else fitScale
        val scaledW = bw * totalScale
        val scaledH = bh * totalScale

        val maxPanX = ((scaledW - vw) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((scaledH - vh) * 0.5f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        val m = Matrix().apply {
            postScale(totalScale, totalScale)
            postTranslate((vw - scaledW) * 0.5f + panX, (vh - scaledH) * 0.5f + panY)
        }
        ivPreview.imageMatrix = m
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        workerHandler.removeCallbacksAndMessages(null)
        val baseCopy = if (::previewBase.isInitialized) previewBase else null
        val srCopy = previewSr2x
        previewSr2x = null
        workerHandler.post {
            gpu.release()
            npuEngine.release()
            if (baseCopy != null && !baseCopy.isRecycled) baseCopy.recycle()
            if (srCopy != null && !srCopy.isRecycled) srCopy.recycle()
        }
        workerThread.quitSafely()
        super.onDestroy()
    }
}
