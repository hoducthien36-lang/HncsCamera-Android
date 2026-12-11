package com.hncscam.app.ui

import android.content.Context
import android.os.Build
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.hncscam.app.R
import com.hncscam.app.camera.CameraLensInfo
import com.hncscam.app.camera.HybridAeMode
import com.hncscam.app.nativecore.HncsNativeCore
import com.hncscam.app.video.TenBitHlgVideoEncoder
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Encapsulates the precision per-lens manual dial (EV / ISO / Shutter / MF + Focus Peaking / CCT)
 * and the one-tap iQOO hardware telemetry dialog so MainActivity stays sleek and uncluttered.
 */
class ProDialController(
    private val context: Context,
    private val root: View,
    private val onEvChanged: (Float) -> Unit,
    private val onHybridAeChanged: (HybridAeMode, Int, Long) -> Unit,
    private val onManualFocusChanged: (Boolean, Float) -> Unit,
    private val onManualWbChanged: (Boolean, Int) -> Unit,
    private val onFullRes50MpToggled: (Boolean) -> Unit
) {
    private enum class Param { EV, ISO, SHUTTER, MF, CCT }

    private val panel: View = root.findViewById(R.id.proControlPanel)
    private val tvSpecs: TextView = root.findViewById(R.id.tvSensorSpecs)
    private val btn50Mp: TextView = root.findViewById(R.id.btnFullRes50Mp)
    private val btnEv: TextView = root.findViewById(R.id.btnProEv)
    private val btnIso: TextView = root.findViewById(R.id.btnProIso)
    private val btnShutter: TextView = root.findViewById(R.id.btnProShutter)
    private val btnMf: TextView = root.findViewById(R.id.btnProMf)
    private val btnCct: TextView = root.findViewById(R.id.btnProCct)
    private val btnReset: TextView = root.findViewById(R.id.btnProResetAuto)
    private val seekDial: SeekBar = root.findViewById(R.id.seekProDial)

    private var activeLens: CameraLensInfo? = null
    private var activeParam = Param.EV
    var isVisible: Boolean = false; private set
    @Volatile var currentEv: Float = 0f; private set
    @Volatile var fullRes50MpEnabled: Boolean = false; private set

    private var isoManual = false
    private var shutterManual = false
    private var manualIso = 200
    private var manualShutterNs = 16_666_667L
    private var mfEnabled = false
    private var mfDiopters = 0f
    private var cctEnabled = false
    private var manualKelvin = 5200

    init {
        btn50Mp.setOnClickListener {
            fullRes50MpEnabled = !fullRes50MpEnabled
            onFullRes50MpToggled(fullRes50MpEnabled)
        }
        btnEv.setOnClickListener { select(Param.EV) }
        btnIso.setOnClickListener { select(Param.ISO) }
        btnShutter.setOnClickListener { select(Param.SHUTTER) }
        btnMf.setOnClickListener {
            if (activeLens?.supportsManualFocus != true) {
                Toast.makeText(context, "当前镜头为定焦镜头，不支持手动对焦", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            select(Param.MF)
        }
        btnCct.setOnClickListener { select(Param.CCT) }

        btnReset.setOnClickListener {
            when (activeParam) {
                Param.EV -> { currentEv = 0f; onEvChanged(0f) }
                Param.ISO -> { isoManual = false; pushAe() }
                Param.SHUTTER -> { shutterManual = false; pushAe() }
                Param.MF -> { mfEnabled = false; onManualFocusChanged(false, 0f) }
                Param.CCT -> { cctEnabled = false; onManualWbChanged(false, manualKelvin) }
            }
            refresh()
        }

        seekDial.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val frac = p / 100f
                val lens = activeLens
                when (activeParam) {
                    Param.EV -> {
                        currentEv = ((frac * 4f - 2f) * 3f).roundToInt() / 3f
                        onEvChanged(currentEv)
                    }
                    Param.ISO -> {
                        val lo = (lens?.isoRange?.lower ?: 50).coerceAtLeast(25).toDouble()
                        val hi = (lens?.isoRange?.upper ?: 6400).coerceAtMost(25600).toDouble()
                        manualIso = exp(ln(lo) + frac * (ln(hi) - ln(lo))).roundToInt()
                        isoManual = true; pushAe()
                    }
                    Param.SHUTTER -> {
                        val lo = (lens?.exposureRangeNs?.lower ?: 100_000L).coerceAtLeast(100_000L).toDouble()
                        val hi = (lens?.exposureRangeNs?.upper ?: 1_000_000_000L).coerceAtMost(4_000_000_000L).toDouble()
                        manualShutterNs = exp(ln(lo) + frac * (ln(hi) - ln(lo))).toLong()
                        shutterManual = true; pushAe()
                    }
                    Param.MF -> {
                        mfDiopters = frac * (lens?.minFocusDiopters ?: 10f)
                        mfEnabled = true
                        onManualFocusChanged(true, mfDiopters)
                    }
                    Param.CCT -> {
                        manualKelvin = (2400 + (frac * 61).roundToInt() * 100).coerceIn(2400, 8500)
                        cctEnabled = true
                        onManualWbChanged(true, manualKelvin)
                    }
                }
                refreshLabels()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    fun toggleVisibility(): Boolean {
        isVisible = !isVisible
        panel.visibility = if (isVisible) View.VISIBLE else View.GONE
        refresh()
        return isVisible
    }

    fun resetManualFocus() {
        mfEnabled = false
        onManualFocusChanged(false, 0f)
        refreshLabels()
    }

    fun bindLensTelemetry(lens: CameraLensInfo, isRaw: Boolean, is50Mp: Boolean, isVideoMode: Boolean) {
        activeLens = lens
        val core = if (HncsNativeCore.isLoaded) "Rust" else "JVM"
        val ois = if (lens.supportsOis) "OIS" else "无OIS"
        val raw = if (isRaw) "12b RAW" else "ISP"
        val mf = if (lens.supportsManualFocus) "MF" else "定焦"
        tvSpecs.text = "$core · ISO ${lens.isoRange.lower}-${lens.isoRange.upper} · $ois · $raw · $mf"

        val canMax = lens.hasDistinctFullResMode && !isVideoMode
        btn50Mp.visibility = if (canMax) View.VISIBLE else View.GONE
        btn50Mp.text = "${lens.fullSensorMp}MP 全像素:${if (is50Mp) "开" else "关"}"
        btn50Mp.setTextColor(ContextCompat.getColor(context, if (is50Mp) R.color.accent_hasselblad else R.color.text_secondary))
        btnMf.alpha = if (lens.supportsManualFocus) 1f else 0.4f
        refresh()
    }

    private fun select(p: Param) {
        activeParam = p
        refresh()
    }

    private fun pushAe() {
        val mode = when {
            isoManual && shutterManual -> HybridAeMode.FULL_MANUAL
            isoManual -> HybridAeMode.ISO_PRIORITY
            shutterManual -> HybridAeMode.SHUTTER_PRIORITY
            else -> HybridAeMode.AUTO
        }
        onHybridAeChanged(mode, manualIso, manualShutterNs)
    }

    private fun refreshLabels() {
        btnEv.text = String.format(Locale.US, "EV %+.1f", currentEv)
        btnIso.text = if (isoManual) "ISO $manualIso" else "ISO 自动"
        btnShutter.text = if (shutterManual) formatShutter(manualShutterNs) else "快门 自动"
        btnMf.text = if (mfEnabled) {
            if (mfDiopters < 0.08f) "MF ∞" else String.format(Locale.US, "MF %.2fm", 1f / mfDiopters)
        } else "对焦 AF"
        btnCct.text = if (cctEnabled) "${manualKelvin}K" else "AWB"
    }

    fun refresh() {
        refreshLabels()
        val tabs = listOf(btnEv to Param.EV, btnIso to Param.ISO, btnShutter to Param.SHUTTER, btnMf to Param.MF, btnCct to Param.CCT)
        for ((btn, p) in tabs) {
            val on = (p == activeParam)
            btn.setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            btn.setTextColor(ContextCompat.getColor(context, if (on) R.color.text_primary else R.color.text_secondary))
        }
        val lens = activeLens
        seekDial.progress = when (activeParam) {
            Param.EV -> (((currentEv + 2f) / 4f) * 100f).roundToInt().coerceIn(0, 100)
            Param.ISO -> {
                val lo = (lens?.isoRange?.lower ?: 50).coerceAtLeast(25).toDouble()
                val hi = (lens?.isoRange?.upper ?: 6400).coerceAtMost(25600).toDouble()
                (((ln(manualIso.coerceAtLeast(25).toDouble()) - ln(lo)) / (ln(hi) - ln(lo)).coerceAtLeast(0.1)) * 100).roundToInt().coerceIn(0, 100)
            }
            Param.SHUTTER -> {
                val lo = (lens?.exposureRangeNs?.lower ?: 100_000L).coerceAtLeast(100_000L).toDouble()
                val hi = (lens?.exposureRangeNs?.upper ?: 1_000_000_000L).coerceAtMost(4_000_000_000L).toDouble()
                (((ln(manualShutterNs.coerceAtLeast(100_000L).toDouble()) - ln(lo)) / (ln(hi) - ln(lo)).coerceAtLeast(0.1)) * 100).roundToInt().coerceIn(0, 100)
            }
            Param.MF -> ((mfDiopters / (lens?.minFocusDiopters ?: 10f).coerceAtLeast(0.1f)) * 100f).roundToInt().coerceIn(0, 100)
            Param.CCT -> (((manualKelvin - 2400f) / 6100f) * 100f).roundToInt().coerceIn(0, 100)
        }
    }

    private fun formatShutter(ns: Long): String =
        if (ns >= 1_000_000_000L) String.format(Locale.US, "%.1fs", ns / 1e9)
        else "1/${(1_000_000_000.0 / ns.coerceAtLeast(1L)).roundToInt()}"

    companion object {
        fun showHardwareDiagnostics(context: Context, lenses: List<CameraLensInfo>) {
            val apvOk = Build.VERSION.SDK_INT >= 36 && TenBitHlgVideoEncoder.isApvHardwareEncoderAvailable()
            val report = buildString {
                appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
                appendLine("Rust 原生核心：${if (HncsNativeCore.isLoaded) "已加载 (v${HncsNativeCore.nativeEngineVersion()} · 8核 Rayon + 16KB对齐)" else "未加载"}")
                appendLine("APV 母带编码器：${if (apvOk) "系统已开放" else "系统未对第三方开放"}")
                appendLine("Ultra HDR (GainMap)：${if (Build.VERSION.SDK_INT >= 34) "支持" else "不支持"}")
                appendLine()
                appendLine("已探测镜头 (${lenses.size} 颗)：")
                for (l in lenses) {
                    val bind = if (l.physicalCameraId != null) "物理直连:${l.physicalCameraId}" else "独立ID:${l.openCameraId}"
                    appendLine("• ${l.displayTitle} [$bind] ${l.eq35mm}mm f/${String.format(Locale.US, "%.1f", l.aperture)} · ${l.fullSensorMp}MP")
                    appendLine("  ISO ${l.isoRange.lower}-${l.isoRange.upper} | RAW:${if (l.supportsRaw) "是" else "否"} | OIS:${if (l.supportsOis) "是" else "否"} | HLG10:${if (l.supportsHlg10) "是" else "否"} | 混合AE:${if (l.supportsHybridAe) "是" else "否"} | 夜视:${if (l.supportsLowLightBoost) "是" else "否"}")
                }
            }.trim()
            AlertDialog.Builder(context)
                .setTitle("iQOO 硬件与算力体检报告")
                .setMessage(report)
                .setPositiveButton("知道了", null)
                .show()
        }
    }
}
