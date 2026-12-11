package com.hncscam.app.storage

import android.content.Context
import android.os.Build
import com.hncscam.app.camera.RawCaptureMode
import com.hncscam.app.camera.StabilizationMode
import com.hncscam.app.color.ColorStyle
import com.hncscam.app.color.HsvLookTable
import com.hncscam.app.color.ImportedColorAsset
import com.hncscam.app.color.ToneCurve1D
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

class CameraPrefs(private val context: Context) {

    private val prefs = context.getSharedPreferences("hncs_camera_prefs", Context.MODE_PRIVATE)
    private val customDcpFile: File get() = File(context.filesDir, "custom_dcp_preset.bin")

    var activeStyle: ColorStyle
        get() = ColorStyle.entries.getOrNull(prefs.getInt("style_ord", 0)) ?: ColorStyle.HASSELBLAD_HNCS
        set(v) { prefs.edit().putInt("style_ord", v.ordinal).apply() }

    var captureMode: RawCaptureMode
        get() = RawCaptureMode.entries.getOrNull(prefs.getInt("capture_mode", RawCaptureMode.MFSR_SUPER_RES.ordinal)) ?: RawCaptureMode.MFSR_SUPER_RES
        set(v) { prefs.edit().putInt("capture_mode", v.ordinal).apply() }

    var stabilizationMode: StabilizationMode
        get() = StabilizationMode.entries.getOrNull(prefs.getInt("stab_mode", 0)) ?: StabilizationMode.HYBRID
        set(v) { prefs.edit().putInt("stab_mode", v.ordinal).apply() }

    var ultraHdrEnabled: Boolean
        get() = prefs.getBoolean("ultra_hdr", Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        set(v) { prefs.edit().putBoolean("ultra_hdr", v).apply() }

    var saveDngEnabled: Boolean
        get() = prefs.getBoolean("save_dng", false)
        set(v) { prefs.edit().putBoolean("save_dng", v).apply() }

    var gridVisible: Boolean
        get() = prefs.getBoolean("grid_visible", false)
        set(v) { prefs.edit().putBoolean("grid_visible", v).apply() }

    var useCustomDcpOnStart: Boolean
        get() = prefs.getBoolean("use_custom_dcp", false)
        set(v) { prefs.edit().putBoolean("use_custom_dcp", v).apply() }

    fun saveCustomDcp(profile: ImportedColorAsset.DcpProfile) {
        runCatching {
            DataOutputStream(customDcpFile.outputStream().buffered()).use { out ->
                out.writeInt(0x48444350)
                out.writeUTF(profile.name.take(32))
                out.writeFloat(profile.baselineExposureEv)
                val t = profile.lookTable
                out.writeInt(t.hueDivs); out.writeInt(t.satDivs); out.writeInt(t.valDivs)
                out.writeBoolean(t.srgbEncoded)
                out.writeInt(t.rgbaData.size)
                for (f in t.rgbaData) out.writeFloat(f)
                val curve = profile.toneCurve?.samples
                out.writeInt(curve?.size ?: 0)
                if (curve != null) for (f in curve) out.writeFloat(f)
            }
            useCustomDcpOnStart = true
        }
    }

    fun loadCustomDcp(): ImportedColorAsset.DcpProfile? {
        if (!useCustomDcpOnStart || !customDcpFile.exists()) return null
        return runCatching {
            DataInputStream(customDcpFile.inputStream().buffered()).use { inp ->
                if (inp.readInt() != 0x48444350) return null
                val name = inp.readUTF()
                val ev = inp.readFloat()
                val hd = inp.readInt(); val sd = inp.readInt(); val vd = inp.readInt()
                val srgbEnc = inp.readBoolean()
                val dataLen = inp.readInt()
                if (hd < 1 || sd < 1 || vd < 1 || dataLen != hd * sd * vd * 4) return null
                val rgba = FloatArray(dataLen) { inp.readFloat() }
                val curveLen = inp.readInt()
                val curve = if (curveLen >= 2) ToneCurve1D(FloatArray(curveLen) { inp.readFloat() }) else null
                ImportedColorAsset.DcpProfile(name, HsvLookTable(hd, sd, vd, srgbEnc, rgba), curve, ev)
            }
        }.getOrNull()
    }

    fun clearCustomDcp() {
        useCustomDcpOnStart = false
        runCatching { customDcpFile.delete() }
    }
}
