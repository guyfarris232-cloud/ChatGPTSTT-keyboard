package com.chatgptstt.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.ln

/**
 * Lightweight live audio meter: a row of rounded bars scrolling right-to-left, fed by
 * MediaRecorder.maxAmplitude().
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val bars = FloatArray(BAR_COUNT)
    private var head = 0
    private var active = false
    private var color = DEFAULT_ACTIVE
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val density = resources.displayMetrics.density

    fun setActive(active: Boolean, color: Int) {
        this.active = active
        this.color = color
        if (!active) {
            synchronized(bars) {
                bars.fill(0f)
                head = 0
            }
        }
        invalidate()
    }

    fun pushAmplitude(amplitude: Int) {
        val clamped = amplitude.coerceIn(0, 32767)
        val normalized = if (clamped <= 0) 0f
        else (ln(clamped.toDouble()) / ln(32767.0)).toFloat().coerceIn(0f, 1f)
        val shaped = if (normalized <= 0f) 0f else (0.12f + 0.88f * normalized).coerceAtMost(1f)
        synchronized(bars) {
            bars[head] = shaped
            head = (head + 1) % BAR_COUNT
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val slot = w / BAR_COUNT
        val barWidth = (slot * 0.52f).coerceAtLeast(2f * density)
        val radius = barWidth / 2f
        val minHeight = 3f * density
        val maxHeight = h * 0.92f

        val snapshot: FloatArray
        val offset: Int
        synchronized(bars) {
            snapshot = bars.copyOf()
            offset = head
        }

        paint.color = if (active) color else DEFAULT_IDLE
        for (i in 0 until BAR_COUNT) {
            val v = snapshot[(offset + i) % BAR_COUNT]
            val barHeight = if (active) {
                (minHeight + (maxHeight - minHeight) * v).coerceIn(minHeight, maxHeight)
            } else {
                minHeight
            }
            val cx = slot * i + slot / 2f
            val cy = h / 2f
            rect.set(
                cx - barWidth / 2f,
                cy - barHeight / 2f,
                cx + barWidth / 2f,
                cy + barHeight / 2f
            )
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }

    companion object {
        private const val BAR_COUNT = 36
        private val DEFAULT_ACTIVE = Color.parseColor("#F85149")
        private val DEFAULT_IDLE = Color.parseColor("#30363D")
    }
}
