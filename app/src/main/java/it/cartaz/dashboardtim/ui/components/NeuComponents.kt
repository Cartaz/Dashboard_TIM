package it.cartaz.dashboardtim.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import it.cartaz.dashboardtim.core.ChartPoint
import it.cartaz.dashboardtim.core.SummaryBuilder
import it.cartaz.dashboardtim.core.VolumeParser
import it.cartaz.dashboardtim.ui.theme.TimPalette
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

@Composable
fun NeuRaisedCard(
    modifier: Modifier = Modifier,
    radius: Dp = 24.dp,
    accentRim: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    val bgBrush = Brush.verticalGradient(
        colors = listOf(TimPalette.SurfaceRaised, TimPalette.SurfaceRaisedBottom),
    )
    val borderBrush = if (accentRim) {
        Brush.linearGradient(listOf(TimPalette.AccentBorder, TimPalette.AccentLine))
    } else {
        Brush.linearGradient(listOf(TimPalette.HighlightTop, TimPalette.ShadowBottom))
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(bgBrush, shape)
            .border(1.dp, borderBrush, shape)
            .padding(contentPadding),
        content = content,
    )
}

@Composable
fun NeuInsetCard(
    modifier: Modifier = Modifier,
    radius: Dp = 16.dp,
    selected: Boolean = false,
    danger: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(12.dp),
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    val borderBrush = when {
        danger -> Brush.linearGradient(listOf(TimPalette.DangerBorder, TimPalette.DangerBorder))
        selected -> Brush.linearGradient(listOf(TimPalette.AccentBorder, TimPalette.AccentLine))
        else -> Brush.linearGradient(listOf(TimPalette.InsetDark, TimPalette.InsetLight))
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(TimPalette.SurfaceInset, shape)
            .border(1.dp, borderBrush, shape)
            .padding(contentPadding),
        content = content,
    )
}

@Composable
fun NeuChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        selected -> TimPalette.SurfaceInset
        else -> TimPalette.SurfaceRaised
    }
    val borderColor = when {
        danger -> TimPalette.DangerBorder
        selected || accent -> TimPalette.AccentBorder
        else -> TimPalette.BorderSubtle
    }
    val textColor = when {
        !enabled -> TimPalette.TextMuted
        danger -> TimPalette.Danger
        selected || accent -> TimPalette.Accent
        else -> TimPalette.TextPrimary
    }

    Surface(
        modifier = modifier
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = bg,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 12.5.sp,
            fontWeight = if (selected || accent || danger) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
        )
    }
}

@Composable
fun neuTextFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TimPalette.TextPrimary,
    unfocusedTextColor = TimPalette.TextPrimary,
    focusedContainerColor = TimPalette.SurfaceInset,
    unfocusedContainerColor = TimPalette.SurfaceInset,
    focusedBorderColor = TimPalette.Accent,
    unfocusedBorderColor = TimPalette.BorderSubtle,
    cursorColor = TimPalette.Accent,
)

@Composable
fun SectionEyebrow(
    text: String,
    color: Color = TimPalette.TextMuted,
    fontSize: TextUnit = 10.sp,
    letterSpacing: TextUnit = 0.8.sp,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        text = text,
        color = color,
        fontSize = fontSize,
        fontWeight = FontWeight.Bold,
        letterSpacing = letterSpacing,
        maxLines = maxLines,
    )
}

@Composable
fun DashboardLogoMark(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = min(w, h) / 64f

        val arcSize = Size(36f * s, 36f * s)
        val arcTopLeft = Offset(14f * s, 14f * s)

        // Base arc
        drawArc(
            color = Color(0xFF3A3A3A),
            startAngle = 140f,
            sweepAngle = 260f,
            useCenter = false,
            topLeft = arcTopLeft,
            size = arcSize,
            style = Stroke(width = 5.2f * s, cap = StrokeCap.Round),
        )
        // Active orange arc
        drawArc(
            color = TimPalette.Accent,
            startAngle = 140f,
            sweepAngle = 168f,
            useCenter = false,
            topLeft = arcTopLeft,
            size = arcSize,
            style = Stroke(width = 5.2f * s, cap = StrokeCap.Round),
        )
        // Center dot + needle
        val center = Offset(32f * s, 36f * s)
        drawLine(
            color = TimPalette.TextPrimary,
            start = center,
            end = Offset(43f * s, 25f * s),
            strokeWidth = 3.2f * s,
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = TimPalette.Accent,
            radius = 4.2f * s,
            center = center,
        )
        // Bottom indicator bar
        drawRoundRect(
            color = TimPalette.Accent.copy(alpha = 0.85f),
            topLeft = Offset(22f * s, 47f * s),
            size = Size(20f * s, 4f * s),
            cornerRadius = CornerRadius(2f * s, 2f * s),
        )
    }
}

/**
 * 260° open speedometer gauge for remaining GB.
 * Starts 100% full and drains down to 0% as GB are consumed
 * (turning warm amber when <= 15% remains and red when [overLimit]).
 */
@Composable
fun UsageGaugeCanvas(
    remainingPercent: Float,
    overLimit: Boolean,
    modifier: Modifier = Modifier,
) {
    val targetFill = if (overLimit) 100f else remainingPercent.coerceIn(0f, 100f)
    val animatedFill by animateFloatAsState(
        targetValue = targetFill,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "gaugeFill",
    )

    Canvas(modifier = modifier) {
        val minDim = min(size.width, size.height)
        if (minDim < 24f) return@Canvas

        val cx = size.width * 0.5f
        val cy = size.height * 0.52f
        val strokeW = (minDim * 0.068f).coerceIn(11.dp.toPx(), 15.dp.toPx())
        val radius = (minDim * 0.44f - strokeW * 0.5f).coerceAtLeast(24f)
        val topLeft = Offset(cx - radius, cy - radius)
        val arcSize = Size(radius * 2f, radius * 2f)

        val startAngle = 140f
        val sweepAngle = 260f

        // Recessed dark track shadow
        drawArc(
            color = Color(0x94000000),
            startAngle = startAngle,
            sweepAngle = sweepAngle,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeW + 3.dp.toPx(), cap = StrokeCap.Round),
        )

        // Track
        drawArc(
            color = TimPalette.GaugeTrack,
            startAngle = startAngle,
            sweepAngle = sweepAngle,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeW, cap = StrokeCap.Round),
        )

        // 25%, 50%, 75% tick marks
        val rIn = radius - strokeW * 0.5f - 6.dp.toPx()
        val rOut = rIn - 5.dp.toPx()
        for (t in 1..3) {
            val rad = Math.toRadians((startAngle + sweepAngle * (t * 0.25f)).toDouble())
            drawLine(
                color = Color(0x22FFFFFF),
                start = Offset(cx + (cos(rad) * rIn).toFloat(), cy + (sin(rad) * rIn).toFloat()),
                end = Offset(cx + (cos(rad) * rOut).toFloat(), cy + (sin(rad) * rOut).toFloat()),
                strokeWidth = 1.5.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }

        // Active arc + outer glow
        if (animatedFill > 0.2f) {
            val activeSweep = sweepAngle * (animatedFill / 100f)
            val isWarn = animatedFill <= 15f
            val arcColor = when {
                overLimit -> TimPalette.Danger
                isWarn -> TimPalette.GaugeWarn
                else -> TimPalette.Accent
            }
            val glowColor = if (overLimit) {
                TimPalette.Danger.copy(alpha = 0.20f)
            } else {
                TimPalette.Accent.copy(alpha = 0.20f)
            }

            drawArc(
                color = glowColor,
                startAngle = startAngle,
                sweepAngle = activeSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW + 7.dp.toPx(), cap = StrokeCap.Round),
            )
            drawArc(
                color = arcColor,
                startAngle = startAngle,
                sweepAngle = activeSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )
        }
    }
}

private const val Y_TICKS = 4

/**
 * Interactive daily bar chart with dashed budget reference line and tap-to-inspect tooltip.
 */
@Composable
fun DailyBarChartCanvas(
    points: List<ChartPoint>,
    dailyBudgetGb: Double,
    selectedIso: String,
    onSelectDay: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val selectedPoint = points.firstOrNull { it.isoDate == selectedIso }

    Column(modifier = modifier) {
        if (selectedPoint != null) {
            val gbStr = VolumeParser.formatGb(selectedPoint.gb, 2)
            NeuInsetCard(
                radius = 12.dp,
                selected = true,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = selectedPoint.fullLabel,
                        color = TimPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "$gbStr · ${VolumeParser.formatBlocksLabel(selectedPoint.blocks)}",
                        color = TimPalette.Accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        val padLeftPx = with(density) { 40.dp.toPx() }
        val padRightPx = with(density) { 8.dp.toPx() }
        val padTopPx = with(density) { 10.dp.toPx() }
        val padBottomPx = with(density) { 24.dp.toPx() }
        val axisTextSizePx = with(density) { 10.sp.toPx() }
        val yLabelPaint = remember(axisTextSizePx) {
            android.graphics.Paint().apply {
                isAntiAlias = true
                textSize = axisTextSizePx
                color = TimPalette.TextMuted.toArgb()
                textAlign = android.graphics.Paint.Align.RIGHT
            }
        }
        val xLabelPaint = remember(axisTextSizePx) {
            android.graphics.Paint().apply {
                isAntiAlias = true
                textSize = axisTextSizePx
                textAlign = android.graphics.Paint.Align.CENTER
            }
        }
        val dashEffect = remember(density) {
            with(density) { PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()), 0f) }
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(172.dp)
                .pointerInput(points) {
                    detectTapGestures { offset ->
                        if (points.isEmpty()) return@detectTapGestures
                        val plotW = size.width - padLeftPx - padRightPx
                        if (plotW <= 0f || offset.x < padLeftPx || offset.x > padLeftPx + plotW) {
                            return@detectTapGestures
                        }
                        val idx = (((offset.x - padLeftPx) / plotW) * points.size)
                            .toInt()
                            .coerceIn(0, points.lastIndex)
                        onSelectDay(points[idx].isoDate)
                    }
                },
        ) {
            val plotW = max(20f, size.width - padLeftPx - padRightPx)
            val plotH = max(20f, size.height - padTopPx - padBottomPx)
            val maxY = SummaryBuilder.computeChartMaxY(points, dailyBudgetGb, Y_TICKS)

            // Gridlines + Y-axis labels
            for (t in 0..Y_TICKS) {
                val frac = t.toFloat() / Y_TICKS.toFloat()
                val y = padTopPx + plotH * (1f - frac)
                drawLine(
                    color = if (t == 0) Color(0x1CFFFFFF) else Color(0x0CFFFFFF),
                    start = Offset(padLeftPx, y),
                    end = Offset(padLeftPx + plotW, y),
                    strokeWidth = 1.dp.toPx(),
                )
                val valGb = Math.round(maxY * frac)
                drawContext.canvas.nativeCanvas.drawText(
                    "${valGb}G",
                    padLeftPx - 6.dp.toPx(),
                    y + axisTextSizePx * 0.35f,
                    yLabelPaint,
                )
            }

            // Dashed horizontal budget line
            if (dailyBudgetGb > 0.0 && dailyBudgetGb <= maxY) {
                val budgetY = padTopPx + plotH * (1f - (dailyBudgetGb / maxY).toFloat())
                drawLine(
                    color = TimPalette.Accent.copy(alpha = 0.50f),
                    start = Offset(padLeftPx, budgetY),
                    end = Offset(padLeftPx + plotW, budgetY),
                    strokeWidth = 1.3.dp.toPx(),
                    pathEffect = dashEffect,
                )
            }

            if (points.isEmpty()) return@Canvas

            val n = points.size
            val step = plotW / n.toFloat()
            val barW = (step * 0.66f).coerceIn(3.dp.toPx(), 20.dp.toPx())
            val labelStride = when {
                n > 24 -> (n + 7) / 8
                n > 14 -> 2
                else -> 1
            }

            for ((i, pt) in points.withIndex()) {
                val centerX = padLeftPx + step * (i + 0.5f)
                val left = centerX - barW * 0.5f
                val ratio = (pt.gb / maxY).toFloat().coerceIn(0f, 1f)
                val barH = if (pt.gb > 0.0) max(ratio * plotH, 3.dp.toPx()) else 2.dp.toPx()
                val top = padTopPx + plotH - barH
                val isSelected = pt.isoDate == selectedIso
                val overBudget = dailyBudgetGb > 0.0 && pt.gb > dailyBudgetGb

                if (isSelected) {
                    drawRect(
                        color = TimPalette.Accent.copy(alpha = 0.12f),
                        topLeft = Offset(padLeftPx + step * i, padTopPx),
                        size = Size(step, plotH),
                    )
                }

                val barColor = when {
                    pt.gb <= 0.0 -> TimPalette.BarEmpty
                    isSelected -> TimPalette.BarSelected
                    overBudget -> TimPalette.Danger
                    pt.isToday -> TimPalette.BarToday
                    else -> TimPalette.BarNormal
                }

                val r = min(4.dp.toPx(), min(barW * 0.5f, barH * 0.5f))
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(left, top),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(r, r),
                )

                if (i % labelStride == 0 || i == n - 1 || isSelected) {
                    xLabelPaint.color = if (isSelected || pt.isToday) {
                        TimPalette.TextPrimary.toArgb()
                    } else {
                        TimPalette.TextMuted.toArgb()
                    }
                    drawContext.canvas.nativeCanvas.drawText(
                        pt.dayNum,
                        centerX,
                        padTopPx + plotH + 16.dp.toPx(),
                        xLabelPaint,
                    )
                }
            }
        }
    }
}

@Composable
fun RowUsageBar(
    ratio: Float,
    overBudget: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(4.dp)
    val clamped = ratio.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .height(6.dp)
            .clip(shape)
            .background(TimPalette.GaugeTrack),
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped.coerceAtLeast(0.03f))
                    .fillMaxHeight()
                    .clip(shape)
                    .background(if (overBudget) TimPalette.Danger else TimPalette.Accent),
            )
        }
    }
}
