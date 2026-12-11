package com.hncscam.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

class GridOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF
        strokeWidth = 1.5f
    }

    private val refLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        strokeWidth = 2.5f
        strokeCap = Paint.Cap.ROUND
    }

    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
    }

    private var horizonRollDeg = 0f

    fun updateHorizonRoll(deg: Float) {
        if (abs(deg - horizonRollDeg) > 0.25f) {
            horizonRollDeg = deg
            if (visibility == VISIBLE) invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        // 1. Rule-of-thirds 3x3 grid
        canvas.drawLine(w / 3f, 0f, w / 3f, h, gridPaint)
        canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, gridPaint)
        canvas.drawLine(0f, h / 3f, w, h / 3f, gridPaint)
        canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, gridPaint)

        // 2. Minimalist Hasselblad-style center horizon level indicator (nearest 90 deg)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val halfLen = w * 0.09f

        // Compute deviation from nearest 90° cardinal (supports portrait & landscape!)
        var dev = horizonRollDeg % 90f
        if (dev > 45f) dev -= 90f
        if (dev < -45f) dev += 90f
        val isLevel = abs(dev) <= 1.3f

        // Fixed horizontal reference ticks
        canvas.drawLine(cx - halfLen * 1.45f, cy, cx - halfLen * 1.05f, cy, refLinePaint)
        canvas.drawLine(cx + halfLen * 1.05f, cy, cx + halfLen * 1.45f, cy, refLinePaint)

        // Rotating horizon bar (turns Hasselblad orange when level!)
        levelPaint.color = if (isLevel) 0xFFFF6A00.toInt() else 0xDDFFFFFF.toInt()
        canvas.save()
        canvas.rotate(-dev, cx, cy)
        canvas.drawLine(cx - halfLen, cy, cx + halfLen, cy, levelPaint)
        canvas.restore()
    }
}
