package it.cartaz.dashboardtim.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import it.cartaz.dashboardtim.core.ChartPoint
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * High-DPI Canvas renderers for the Home Screen Widget:
 * - Signature 260° open speedometer arc gauge (matching desktop `widgets.rs`)
 * - Compact 14-day daily usage bar chart with dashed daily budget line
 */
object WidgetGraphicsRenderer {

    private val COLOR_ACCENT = Color.rgb(255, 102, 0)
    private val COLOR_DANGER = Color.rgb(255, 77, 61)
    private val COLOR_WARN = Color.rgb(255, 136, 38)
    private val COLOR_TRACK = Color.rgb(32, 32, 32)
    private val COLOR_BAR_NORMAL = Color.rgb(217, 87, 0)
    private val COLOR_BAR_TODAY = Color.rgb(255, 145, 71)
    private val COLOR_BAR_EMPTY = Color.rgb(44, 44, 44)
    private val COLOR_AXIS = Color.rgb(112, 112, 112)
    private val COLOR_TEXT_PRIMARY = Color.rgb(225, 225, 225)

    fun renderGaugeBitmap(
        sizePx: Int,
        remainingPercent: Float,
        overLimit: Boolean,
    ): Bitmap {
        val dim = sizePx.coerceIn(64, 384)
        val bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val cx = dim * 0.5f
        val cy = dim * 0.52f
        val strokeW = (dim * 0.088f).coerceIn(8f, 24f)
        val radius = (dim * 0.44f - strokeW * 0.5f).coerceAtLeast(16f)
        val oval = RectF(cx - radius, cy - radius, cx + radius, cy + radius)

        val startAngle = 140f
        val sweepAngle = 260f

        // Deep inset shadow beneath track
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeW + (dim * 0.02f).coerceAtLeast(2f)
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(150, 0, 0, 0)
        }
        canvas.drawArc(oval, startAngle, sweepAngle, false, shadowPaint)

        // Track
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeW
            strokeCap = Paint.Cap.ROUND
            color = COLOR_TRACK
        }
        canvas.drawArc(oval, startAngle, sweepAngle, false, trackPaint)

        // 25%, 50%, 75% tick marks
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (dim * 0.008f).coerceAtLeast(1.5f)
            color = Color.argb(36, 255, 255, 255)
        }
        val rIn = radius - strokeW * 0.5f - dim * 0.025f
        val rOut = rIn - dim * 0.032f
        for (t in 1..3) {
            val rad = Math.toRadians((startAngle + sweepAngle * (t * 0.25f)).toDouble())
            canvas.drawLine(
                cx + (cos(rad) * rIn).toFloat(),
                cy + (sin(rad) * rIn).toFloat(),
                cx + (cos(rad) * rOut).toFloat(),
                cy + (sin(rad) * rOut).toFloat(),
                tickPaint,
            )
        }

        // Active arc + outer soft glow (starts 100% full and drains as GB are consumed)
        val fillPct = if (overLimit) 100f else remainingPercent.coerceIn(0f, 100f)
        if (fillPct > 0.2f) {
            val activeSweep = sweepAngle * (fillPct / 100f)
            val isWarn = fillPct <= 15f
            val arcColor = when {
                overLimit -> COLOR_DANGER
                isWarn -> COLOR_WARN
                else -> COLOR_ACCENT
            }
            val glowColor = if (overLimit) {
                Color.argb(56, 255, 77, 61)
            } else {
                Color.argb(56, 255, 102, 0)
            }

            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW + (dim * 0.045f).coerceAtLeast(6f)
                strokeCap = Paint.Cap.ROUND
                color = glowColor
            }
            canvas.drawArc(oval, startAngle, activeSweep, false, glowPaint)

            val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW
                strokeCap = Paint.Cap.ROUND
                color = arcColor
            }
            canvas.drawArc(oval, startAngle, activeSweep, false, activePaint)
        }

        return bmp
    }

    fun renderMiniBarChartBitmap(
        widthPx: Int,
        heightPx: Int,
        points: List<ChartPoint>,
        dailyBudgetGb: Double,
        density: Float,
    ): Bitmap {
        val w = widthPx.coerceIn(120, 1200)
        val h = heightPx.coerceIn(60, 480)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val padLeft = 6f * density
        val padRight = 6f * density
        val padTop = 8f * density
        val padBottom = 18f * density
        val plotW = max(20f, w - padLeft - padRight)
        val plotH = max(20f, h - padTop - padBottom)

        val highest = max(
            dailyBudgetGb * 1.15,
            points.maxOfOrNull { it.gb } ?: 0.0,
        )
        val maxY = max(ceil(highest / 4.0) * 4.0, 4.0)

        // Subtle baseline & mid gridline
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(20, 255, 255, 255)
            strokeWidth = max(1f, density * 0.8f)
        }
        canvas.drawLine(padLeft, padTop + plotH, padLeft + plotW, padTop + plotH, gridPaint)
        gridPaint.color = Color.argb(12, 255, 255, 255)
        canvas.drawLine(padLeft, padTop + plotH * 0.5f, padLeft + plotW, padTop + plotH * 0.5f, gridPaint)

        // Dashed daily budget line
        if (dailyBudgetGb > 0.0 && dailyBudgetGb <= maxY) {
            val budgetY = padTop + plotH * (1f - (dailyBudgetGb / maxY).toFloat())
            val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(1.2f, density * 1.1f)
                color = Color.argb(128, 255, 102, 0)
                pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
            }
            val p = Path().apply {
                moveTo(padLeft, budgetY)
                lineTo(padLeft + plotW, budgetY)
            }
            canvas.drawPath(p, dashPaint)
        }

        if (points.isEmpty()) return bmp

        val n = points.size
        val step = plotW / n.toFloat()
        val barW = (step * 0.62f).coerceIn(3f * density, 18f * density)

        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 9.5f * density
        }

        val stride = if (n > 10) 2 else 1

        for ((i, pt) in points.withIndex()) {
            val centerX = padLeft + step * (i + 0.5f)
            val left = centerX - barW * 0.5f
            val ratio = (pt.gb / maxY).toFloat().coerceIn(0f, 1f)
            val barH = if (pt.gb > 0.0) max(ratio * plotH, 3f * density) else 2f * density
            val top = padTop + plotH - barH
            val overBudget = dailyBudgetGb > 0.0 && pt.gb > dailyBudgetGb

            barPaint.color = when {
                pt.gb <= 0.0 -> COLOR_BAR_EMPTY
                overBudget -> COLOR_DANGER
                pt.isToday -> COLOR_BAR_TODAY
                else -> COLOR_BAR_NORMAL
            }

            val r = min(4f * density, min(barW * 0.5f, barH * 0.5f))
            val radii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            val path = Path().apply {
                addRoundRect(RectF(left, top, left + barW, padTop + plotH), radii, Path.Direction.CW)
            }
            canvas.drawPath(path, barPaint)

            if (i % stride == 0 || i == n - 1 || pt.isToday) {
                labelPaint.color = if (pt.isToday) COLOR_TEXT_PRIMARY else COLOR_AXIS
                canvas.drawText(pt.dayNum, centerX, h - 3f * density, labelPaint)
            }
        }

        return bmp
    }
}
