package com.hncscam.app.ui

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.hncscam.app.R
import com.hncscam.app.camera.CameraLensInfo
import java.util.Locale

data class MenuActionItem(
    val label: String,
    val highlighted: Boolean = false,
    val onClick: () -> Unit
)

object CameraMenuHelper {

    fun populateMenu(context: Context, container: LinearLayout, items: List<MenuActionItem>) {
        container.removeAllViews()
        val d = context.resources.displayMetrics.density
        for (item in items) {
            val tv = TextView(context).apply {
                text = item.label
                textSize = 12.5f
                setPadding((14 * d).toInt(), (9 * d).toInt(), (14 * d).toInt(), (9 * d).toInt())
                setTextColor(ContextCompat.getColor(context, if (item.highlighted) R.color.accent_hasselblad else R.color.text_primary))
                setOnClickListener { item.onClick() }
            }
            container.addView(tv)
        }
    }

    fun populateLensPicker(
        context: Context,
        container: LinearLayout,
        lenses: List<CameraLensInfo>,
        active: CameraLensInfo?,
        onSelect: (CameraLensInfo) -> Unit
    ) {
        container.removeAllViews()
        val d = context.resources.displayMetrics.density
        for (lens in lenses) {
            val selected = (lens == active)
            val idTag = lens.physicalCameraId?.let { "P$it" } ?: "ID${lens.openCameraId}"
            val tags = buildString {
                append("${lens.eq35mm}mm f/${String.format(Locale.US, "%.1f", lens.aperture)}")
                append(" · ${lens.fullSensorMp}MP")
                if (lens.supportsRaw && lens.defaultZoom in 0.95f..1.15f) append(" · RAW")
                append(" [$idTag]")
            }
            val tv = TextView(context).apply {
                text = "${lens.displayTitle}  $tags"
                textSize = 12f
                setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
                setTextColor(ContextCompat.getColor(context, if (selected) R.color.accent_hasselblad else R.color.text_primary))
                setBackgroundResource(if (selected) R.drawable.bg_pill_inactive else 0)
                setOnClickListener { onSelect(lens) }
            }
            container.addView(tv)
        }
    }
}
