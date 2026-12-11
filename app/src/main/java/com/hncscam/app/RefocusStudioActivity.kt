package com.hncscam.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hncscam.app.ai.DepthMap3D
import com.hncscam.app.ai.OpticalBokehMode
import com.hncscam.app.ai.RefocusSessionCache
import com.hncscam.app.gl.OffscreenGpuDeveloper
import com.hncscam.app.storage.PhotoStorage
import java.util.Locale

class RefocusStudioActivity : AppCompatActivity() {

    private lateinit var ivPreview: ImageView
    private lateinit var refocusRing: View
    private lateinit var btnBack: TextView
    private lateinit var btnSave: TextView
    private lateinit var tvHint: TextView
    private lateinit var btnSmooth: TextView
    private lateinit var btnSwirly: TextView
    private lateinit var btnAnamorphic: TextView
    private lateinit var tvApertureLabel: TextView
    private lateinit var seekAperture: SeekBar
    private lateinit var tvRelightLabel: TextView
    private lateinit var seekRelight: SeekBar
    private lateinit var tvLightAngleLabel: TextView
    private lateinit var seekLightAngle: SeekBar

    private lateinit var fullPhoto: Bitmap
    private lateinit var previewBase: Bitmap
    private lateinit var depthMap: DepthMap3D

    private val gpu = OffscreenGpuDeveloper()
    private lateinit var renderThread: HandlerThread
    private lateinit var renderHandler: Handler

    private var bokehMode = OpticalBokehMode.HASSELBLAD_SMOOTH
    private var focusDepth = 0.25f
    private var apertureBlurPx = 15.0f
    private var relightStrength = 0.25f
    private var lightAngleDeg = 40f
    private var currentPreviewBmp: Bitmap? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val photo = RefocusSessionCache.latestPhoto
        val depth = RefocusSessionCache.latestDepth
        if (photo == null || photo.isRecycled || depth == null) {
            Toast.makeText(this, "请先拍一张照片再进入 3D 景深工作室", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        fullPhoto = photo
        depthMap = depth
        focusDepth = depth.focusDepth
        bokehMode = RefocusSessionCache.latestBokehMode

        // Create fast 1080px preview proxy for instant interactive GPU updates
        val scale = (1080f / maxOf(fullPhoto.width, fullPhoto.height)).coerceAtMost(1f)
        previewBase = Bitmap.createScaledBitmap(
            fullPhoto,
            (fullPhoto.width * scale).toInt().coerceAtLeast(128),
            (fullPhoto.height * scale).toInt().coerceAtLeast(128),
            true
        )

        setContentView(R.layout.activity_refocus)
        bindViews()

        renderThread = HandlerThread("RefocusGlThread").apply { start() }
        renderHandler = Handler(renderThread.looper)

        setupControls()
        schedulePreviewRender()
    }

    private fun bindViews() {
        ivPreview = findViewById(R.id.ivRefocusPreview)
        refocusRing = findViewById(R.id.refocusRing)
        btnBack = findViewById(R.id.btnRefocusBack)
        btnSave = findViewById(R.id.btnRefocusSave)
        tvHint = findViewById(R.id.tvRefocusHint)
        btnSmooth = findViewById(R.id.btnLensSmooth)
        btnSwirly = findViewById(R.id.btnLensSwirly)
        btnAnamorphic = findViewById(R.id.btnLensAnamorphic)
        tvApertureLabel = findViewById(R.id.tvApertureLabel)
        seekAperture = findViewById(R.id.seekAperture)
        tvRelightLabel = findViewById(R.id.tvRelightLabel)
        seekRelight = findViewById(R.id.seekRelight)
        tvLightAngleLabel = findViewById(R.id.tvLightAngleLabel)
        seekLightAngle = findViewById(R.id.seekLightAngle)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        btnBack.setOnClickListener { finish() }

        btnSave.setOnClickListener {
            btnSave.isEnabled = false
            btnSave.text = "导出中..."
            val fDepth = focusDepth; val blur = apertureBlurPx; val mode = bokehMode
            val relight = relightStrength; val angRad = Math.toRadians(lightAngleDeg.toDouble()).toFloat()
            val fullScale = fullPhoto.width.toFloat() / previewBase.width.toFloat()

            renderHandler.post {
                runCatching {
                    val out = gpu.renderDepth3dBokehRelight(
                        fullPhoto, depthMap, fDepth, blur * fullScale, mode, relight, angRad
                    )
                    PhotoStorage.saveJpegToGallery(this, out, 0, "${RefocusSessionCache.latestStyleTag}_3D")
                    out.recycle()
                }.onSuccess {
                    runOnUiThread {
                        Toast.makeText(this, "3D 重对焦成片已保存至相册", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }.onFailure { e ->
                    runOnUiThread {
                        btnSave.isEnabled = true
                        btnSave.text = "保存成片"
                        Toast.makeText(this, "导出失败: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        ivPreview.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_UP && v.width > 0 && v.height > 0) {
                val imgAspect = previewBase.width.toFloat() / previewBase.height.toFloat()
                val viewAspect = v.width.toFloat() / v.height.toFloat()
                val drawW = if (imgAspect > viewAspect) v.width.toFloat() else v.height * imgAspect
                val drawH = if (imgAspect > viewAspect) v.width / imgAspect else v.height.toFloat()
                val left = (v.width - drawW) * 0.5f
                val top = (v.height - drawH) * 0.5f
                val nx = ((ev.x - left) / drawW).coerceIn(0f, 1f)
                val ny = ((ev.y - top) / drawH).coerceIn(0f, 1f)

                focusDepth = depthMap.sampleDepthAt(nx, ny)
                tvHint.text = String.format(Locale.US, "焦平面深度 %.2f · 点按任意位置切换焦点", focusDepth)
                showRing(v.x + ev.x, v.y + ev.y)
                schedulePreviewRender()
            }
            true
        }

        val selectLens: (OpticalBokehMode) -> Unit = { m ->
            bokehMode = m
            refreshLensPills()
            schedulePreviewRender()
        }
        btnSmooth.setOnClickListener { selectLens(OpticalBokehMode.HASSELBLAD_SMOOTH) }
        btnSwirly.setOnClickListener { selectLens(OpticalBokehMode.LEICA_SWIRLY) }
        btnAnamorphic.setOnClickListener { selectLens(OpticalBokehMode.ANAMORPHIC_OVAL) }
        refreshLensPills()

        seekAperture.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                // Progress 0..100 maps f/8.0 -> f/1.2 smoothly
                val fStop = 8.0f - (p / 100f) * 6.8f
                apertureBlurPx = (p / 100f) * 24.0f
                tvApertureLabel.text = String.format(Locale.US, "光圈 f/%.1f", fStop)
                schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekRelight.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                relightStrength = p / 100f
                tvRelightLabel.text = "3D布光 ${p}%"
                schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekLightAngle.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                lightAngleDeg = p.toFloat()
                tvLightAngleLabel.text = "光位 ${p}°"
                schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun refreshLensPills() {
        val pairs = listOf(
            btnSmooth to OpticalBokehMode.HASSELBLAD_SMOOTH,
            btnSwirly to OpticalBokehMode.LEICA_SWIRLY,
            btnAnamorphic to OpticalBokehMode.ANAMORPHIC_OVAL
        )
        for ((btn, mode) in pairs) {
            val on = (mode == bokehMode)
            btn.setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            btn.setTextColor(ContextCompat.getColor(this, if (on) R.color.text_primary else R.color.text_secondary))
        }
    }

    private fun showRing(x: Float, y: Float) {
        refocusRing.animate().cancel()
        refocusRing.x = x - refocusRing.width / 2f
        refocusRing.y = y - refocusRing.height / 2f
        refocusRing.scaleX = 1.3f; refocusRing.scaleY = 1.3f; refocusRing.alpha = 0.95f
        refocusRing.animate().scaleX(1f).scaleY(1f).setDuration(160).withEndAction {
            refocusRing.animate().alpha(0f).setStartDelay(500).setDuration(220).start()
        }.start()
    }

    private val renderRunnable = Runnable {
        val bmp = runCatching {
            gpu.renderDepth3dBokehRelight(
                previewBase, depthMap, focusDepth, apertureBlurPx, bokehMode,
                relightStrength, Math.toRadians(lightAngleDeg.toDouble()).toFloat()
            )
        }.getOrNull() ?: return@Runnable
        runOnUiThread {
            if (isDestroyed || isFinishing) { bmp.recycle(); return@runOnUiThread }
            val old = currentPreviewBmp
            currentPreviewBmp = bmp
            ivPreview.setImageBitmap(bmp)
            if (old != null && !old.isRecycled) old.recycle()
        }
    }

    private fun schedulePreviewRender() {
        renderHandler.removeCallbacks(renderRunnable)
        renderHandler.post(renderRunnable)
    }

    override fun onDestroy() {
        renderHandler.removeCallbacksAndMessages(null)
        val baseCopy = if (::previewBase.isInitialized) previewBase else null
        renderHandler.post {
            gpu.release()
            if (baseCopy != null && !baseCopy.isRecycled) baseCopy.recycle()
        }
        renderThread.quitSafely()
        super.onDestroy()
    }
}
