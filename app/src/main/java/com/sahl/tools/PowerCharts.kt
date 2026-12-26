package com.sahl.tools

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure Android Canvas chart primitives for Sahl Tools (zero third-party libs).
 * Styled in Emerald & Gold with automatic light/dark theme contrast.
 */

/** Animated speedometer arc + live download/upload sparkline graph for SpeedActivity. */
class SpeedGaugeView(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density
    private fun px(v: Float) = v * d

    private val trackColor = context.getColor(R.color.line)
    private val emeraldColor = context.getColor(R.color.emerald)
    private val goldColor = context.getColor(R.color.gold)
    private val textColor = context.getColor(R.color.text)
    private val subColor = context.getColor(R.color.sub)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = px(14f)
        color = trackColor
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = px(14f)
        color = emeraldColor
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textSize = px(32f)
        textAlign = Paint.Align.CENTER
        typeface = try {
            Typeface.create(context.resources.getFont(R.font.thmanyah), Typeface.BOLD)
        } catch (_: Throwable) {
            Typeface.DEFAULT_BOLD
        }
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = subColor
        textSize = px(13f)
        textAlign = Paint.Align.CENTER
        typeface = try {
            context.resources.getFont(R.font.thmanyah)
        } catch (_: Throwable) {
            Typeface.DEFAULT
        }
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = px(2.5f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = emeraldColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = (emeraldColor and 0x00FFFFFF) or 0x26000000
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = goldColor
        style = Paint.Style.FILL
    }

    private var currentMbps = 0.0
    private var maxMbps = 100.0
    private var phaseLabel = "Mbps"
    private var isUpload = false
    private val samples = ArrayList<Double>(64)
    private val arcRect = RectF()
    private val sparkPath = Path()
    private val fillPath = Path()

    fun setPhase(label: String, upload: Boolean) {
        phaseLabel = label
        isUpload = upload
        val c = if (upload) goldColor else emeraldColor
        arcPaint.color = c
        linePaint.color = c
        fillPaint.color = (c and 0x00FFFFFF) or 0x28000000
        invalidate()
    }

    fun updateSpeed(mbps: Double) {
        val safe = if (mbps.isFinite() && mbps >= 0.0) mbps else 0.0
        currentMbps = safe
        if (safe > maxMbps * 0.85) {
            maxMbps = when {
                safe > 500 -> 1000.0
                safe > 250 -> 500.0
                safe > 100 -> 250.0
                else -> 150.0
            }
        }
        samples.add(safe)
        if (samples.size > 48) samples.removeAt(0)
        invalidate()
    }

    fun reset(label: String = "Mbps") {
        currentMbps = 0.0
        maxMbps = 100.0
        phaseLabel = label
        isUpload = false
        samples.clear()
        arcPaint.color = emeraldColor
        linePaint.color = emeraldColor
        fillPaint.color = (emeraldColor and 0x00FFFFFF) or 0x26000000
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desiredH = px(215f).toInt()
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val gaugeRadius = min(w * 0.36f, h * 0.42f)
        val cy = gaugeRadius + px(18f)

        arcRect.set(cx - gaugeRadius, cy - gaugeRadius, cx + gaugeRadius, cy + gaugeRadius)
        // 220-degree sweep from 160 to 380 degrees
        canvas.drawArc(arcRect, 160f, 220f, false, trackPaint)

        val frac = (currentMbps / maxMbps).coerceIn(0.0, 1.0).toFloat()
        val sweep = 220f * frac
        if (sweep > 0.5f) {
            canvas.drawArc(arcRect, 160f, sweep, false, arcPaint)
            val rad = Math.toRadians((160f + sweep).toDouble())
            val dotX = cx + (gaugeRadius * cos(rad)).toFloat()
            val dotY = cy + (gaugeRadius * sin(rad)).toFloat()
            canvas.drawCircle(dotX, dotY, px(5.5f), needlePaint)
        }

        canvas.drawText(String.format(java.util.Locale.US, "%.1f", currentMbps), cx, cy + px(6f), valuePaint)
        canvas.drawText(phaseLabel, cx, cy + px(26f), unitPaint)

        // Sparkline below arc
        val sparkTop = cy + gaugeRadius * 0.58f
        val sparkBottom = h - px(10f)
        val sparkLeft = px(16f)
        val sparkRight = w - px(16f)
        val sparkH = (sparkBottom - sparkTop).coerceAtLeast(px(20f))

        if (samples.size >= 2) {
            val peak = (samples.maxOrNull() ?: 1.0).coerceAtLeast(1.0)
            val stepX = (sparkRight - sparkLeft) / (samples.size - 1).coerceAtLeast(1)
            sparkPath.reset()
            fillPath.reset()
            for (i in samples.indices) {
                val x = sparkLeft + i * stepX
                val y = sparkBottom - (samples[i] / peak).toFloat() * sparkH
                if (i == 0) {
                    sparkPath.moveTo(x, y)
                    fillPath.moveTo(x, sparkBottom)
                    fillPath.lineTo(x, y)
                } else {
                    sparkPath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(sparkLeft + (samples.size - 1) * stepX, sparkBottom)
            fillPath.close()
            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(sparkPath, linePaint)
        }
    }
}

/** Circular Emerald & Gold progress ring for FocusActivity timer. */
class FocusRingView(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density
    private fun px(v: Float) = v * d

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = px(10f)
        color = context.getColor(R.color.line)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = px(10f)
        color = context.getColor(R.color.emerald)
    }
    private val goldColor = context.getColor(R.color.gold)
    private val emeraldColor = context.getColor(R.color.emerald)
    private val rect = RectF()
    private var progress = 0f

    fun setProgress(frac: Float, active: Boolean) {
        progress = frac.coerceIn(0f, 1f)
        ringPaint.color = if (active) emeraldColor else goldColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = px(10f)
        val size = min(width, height).toFloat() - pad * 2f
        val left = (width - size) / 2f
        val top = (height - size) / 2f
        rect.set(left, top, left + size, top + size)
        canvas.drawArc(rect, 0f, 360f, false, trackPaint)
        val sweep = 360f * progress
        if (sweep > 0.5f) {
            canvas.drawArc(rect, -90f, sweep, false, ringPaint)
        }
    }
}

/** Segmented rounded horizontal comparison bar (e.g. Mobile vs Wi-Fi, Storage used vs free). */
class StackedBarView(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density
    private fun px(v: Float) = v * d

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.line) }
    private val p1 = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.emerald) }
    private val p2 = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.gold) }
    private val rect = RectF()
    private var firstFrac = 0f
    private var secondFrac = 0f

    fun setValues(first: Long, second: Long) {
        val total = (first + second).coerceAtLeast(1L).toDouble()
        firstFrac = (first / total).toFloat().coerceIn(0f, 1f)
        secondFrac = (second / total).toFloat().coerceIn(0f, 1f - firstFrac)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize(px(12f).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = height / 2f
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, r, r, bgPaint)
        val w1 = width * firstFrac
        val w2 = width * secondFrac
        if (w1 > 1f) {
            rect.set(0f, 0f, w1, height.toFloat())
            canvas.drawRoundRect(rect, r, r, p1)
        }
        if (w2 > 1f) {
            val start = (w1 + if (w1 > 0f) px(2f) else 0f).coerceAtMost(width.toFloat())
            rect.set(start, 0f, (start + w2).coerceAtMost(width.toFloat()), height.toFloat())
            canvas.drawRoundRect(rect, r, r, p2)
        }
    }
}
