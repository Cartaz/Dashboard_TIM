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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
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
import it.cartaz.dashboardtim.ui.ToastBanner
import it.cartaz.dashboardtim.ui.theme.TimPalette
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private val RAISED_BG_BRUSH = Brush.verticalGradient(
    colors = listOf(TimPalette.SurfaceRaised, TimPalette.SurfaceRaisedBottom),
)
private val RAISED_BORDER_BRUSH = Brush.linearGradient(
    listOf(TimPalette.HighlightTop, TimPalette.ShadowBottom),
)
private val ACCENT_BORDER_BRUSH = Brush.linearGradient(
    listOf(TimPalette.AccentBorder, TimPalette.AccentLine),
)
private val INSET_BORDER_BRUSH = Brush.linearGradient(
    listOf(TimPalette.InsetDark, TimPalette.InsetLight),
)
private val DANGER_BORDER_BRUSH = SolidColor(TimPalette.DangerBorder)
private val CHIP_SHAPE = RoundedCornerShape(14.dp)

@Composable
fun NeuRaisedCard(
    modifier: Modifier = Modifier,
    radius: Dp = 24.dp,
    accentRim: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = remember(radius) { RoundedCornerShape(radius) }
    val borderBrush = if (accentRim) ACCENT_BORDER_BRUSH else RAISED_BORDER_BRUSH
    Box(
        modifier = modifier
            .background(RAISED_BG_BRUSH, shape)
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
    val shape = remember(radius) { RoundedCornerShape(radius) }
    val borderBrush = when {
        danger -> DANGER_BORDER_BRUSH
        selected -> ACCENT_BORDER_BRUSH
        else -> INSET_BORDER_BRUSH
    }
    Box(
        modifier = modifier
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
            .clip(CHIP_SHAPE)
            .clickable(enabled = enabled, onClick = onClick),
        shape = CHIP_SHAPE,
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
fun ToastCard(
    toast: ToastBanner,
    onDismiss: () -> Unit,
) {
    NeuRaisedCard(
        radius = 16.dp,
        accentRim = !toast.isError,
        contentPadding = PaddingValues(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onDismiss),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(36.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (toast.isError) TimPalette.Danger else TimPalette.Accent),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = toast.title,
                    color = TimPalette.TextPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = toast.message,
                    color = TimPalette.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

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
private val GRID_BASE_COLOR = Color(0x1CFFFFFF)
private val GRID_LINE_COLOR = Color(0x0CFFFFFF)
private val BUDGET_LINE_COLOR = TimPalette.Accent.copy(alpha = 0.50f)
private val SELECT_BG_COLOR = TimPalette.Accent.copy(alpha = 0.12f)
private val TEXT_PRIMARY_ARGB = TimPalette.TextPrimary.toArgb()
private val TEXT_MUTED_ARGB = TimPalette.TextMuted.toArgb()

/**
 * Interactive daily bar chart with dashed budget reference line and tap-to-inspect tooltip.
 * Pre-computes static bar geometry into primitive arrays via [drawWithCache] so dense 365-day
 * ranges avoid 4x bar overlap and round-rect anti-aliasing overhead, and day taps redraw without
 * recomputing chart geometry.
 */
@Composable
fun DailyBarChartCanvas(
    points: List<ChartPoint>,
    dailyBudgetGb: Double,
    selectedIso: String,
    onSelectDay: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isoToIndex = remember(points) {
        HashMap<String, Int>(points.size * 2).apply {
            for (i in points.indices) put(points[i].isoDate, i)
        }
    }
    val selectedIdx = if (selectedIso.isEmpty()) -1 else (isoToIndex[selectedIso] ?: -1)
    val selectedPoint = if (selectedIdx >= 0) points[selectedIdx] else null

    Column(modifier = modifier) {
        ChartTooltipBanner(selectedPoint = selectedPoint)
        DailyBarChartPlot(
            points = points,
            dailyBudgetGb = dailyBudgetGb,
            selectedIdx = selectedIdx,
            onSelectDay = onSelectDay,
        )
    }
}

@Composable
private fun ChartTooltipBanner(selectedPoint: ChartPoint?) {
    if (selectedPoint == null) return
    val gbStr = remember(selectedPoint.gb) { VolumeParser.formatGb(selectedPoint.gb, 2) }
    val blocksStr = remember(selectedPoint.blocks) { VolumeParser.formatBlocksLabel(selectedPoint.blocks) }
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
                text = "$gbStr · $blocksStr",
                color = TimPalette.Accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun DailyBarChartPlot(
    points: List<ChartPoint>,
    dailyBudgetGb: Double,
    selectedIdx: Int,
    onSelectDay: (String) -> Unit,
) {
    val density = LocalDensity.current
    val maxY = remember(points, dailyBudgetGb) {
        SummaryBuilder.computeChartMaxY(points, dailyBudgetGb, Y_TICKS)
    }

    val padLeftPx = with(density) { 40.dp.toPx() }
    val padRightPx = with(density) { 8.dp.toPx() }
    val padTopPx = with(density) { 10.dp.toPx() }
    val padBottomPx = with(density) { 24.dp.toPx() }
    val axisTextSizePx = with(density) { 10.sp.toPx() }
    val yLabelOffsetX = with(density) { 6.dp.toPx() }
    val xLabelOffsetY = with(density) { 16.dp.toPx() }
    val gridStrokePx = with(density) { 1.dp.toPx() }
    val budgetStrokePx = with(density) { 1.3.dp.toPx() }
    val minNonZeroBarH = with(density) { 3.dp.toPx() }
    val emptyBarH = with(density) { 2.dp.toPx() }
    val maxBarW = with(density) { 20.dp.toPx() }
    val defaultMinBarW = with(density) { 3.dp.toPx() }
    val maxCornerR = with(density) { 4.dp.toPx() }

    val yLabelPaint = remember(axisTextSizePx) {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = axisTextSizePx
            color = TEXT_MUTED_ARGB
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

    // Wrap selectedIdx in a state holder read only inside onDrawBehind so drawWithCache
    // never invalidates cached static bar geometry when the user taps between days.
    val selectedIdxState = remember { androidx.compose.runtime.mutableIntStateOf(selectedIdx) }
    selectedIdxState.intValue = selectedIdx

    Spacer(
        modifier = Modifier
            .fillMaxWidth()
            .height(172.dp)
            .pointerInput(points, density) {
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
            }
            .drawWithCache {
                val plotW = max(20f, size.width - padLeftPx - padRightPx)
                val plotH = max(20f, size.height - padTopPx - padBottomPx)
                val gridY = FloatArray(Y_TICKS + 1)
                val yLabels = Array(Y_TICKS + 1) { t ->
                    val frac = t.toFloat() / Y_TICKS.toFloat()
                    gridY[t] = padTopPx + plotH * (1f - frac)
                    "${Math.round(maxY * frac)}G"
                }
                val hasBudgetLine = dailyBudgetGb > 0.0 && dailyBudgetGb <= maxY
                val budgetY = if (hasBudgetLine) {
                    padTopPx + plotH * (1f - (dailyBudgetGb / maxY).toFloat())
                } else {
                    0f
                }

                val n = points.size
                val step = if (n > 0) plotW / n.toFloat() else 0f
                val minBarW = min(defaultMinBarW, max(1f, step * 0.75f))
                val barW = if (n > 0) (step * 0.66f).coerceIn(minBarW, maxBarW) else 0f
                val labelStride = when {
                    n > 24 -> (n + 7) / 8
                    n > 14 -> 2
                    else -> 1
                }
                val useRoundCorners = barW >= 3f
                val barLeft = FloatArray(n)
                val barTop = FloatArray(n)
                val barHeight = FloatArray(n)
                val barRadius = FloatArray(n)
                val barColorKind = ByteArray(n) // 0=empty, 1=normal, 2=today, 3=danger
                val barCenterX = FloatArray(n)

                for (i in 0 until n) {
                    val pt = points[i]
                    val cx = padLeftPx + step * (i + 0.5f)
                    barCenterX[i] = cx
                    barLeft[i] = cx - barW * 0.5f
                    val ratio = (pt.gb / maxY).toFloat().coerceIn(0f, 1f)
                    val bh = if (pt.gb > 0.0) max(ratio * plotH, minNonZeroBarH) else emptyBarH
                    barHeight[i] = bh
                    barTop[i] = padTopPx + plotH - bh
                    barRadius[i] = if (useRoundCorners) min(maxCornerR, min(barW * 0.5f, bh * 0.5f)) else 0f
                    val overBudget = dailyBudgetGb > 0.0 && pt.gb > dailyBudgetGb
                    barColorKind[i] = when {
                        pt.gb <= 0.0 -> 0
                        overBudget -> 3
                        pt.isToday -> 2
                        else -> 1
                    }
                }

                val xLabelY = padTopPx + plotH + xLabelOffsetY
                val yLabelX = padLeftPx - yLabelOffsetX
                val plotRight = padLeftPx + plotW

                onDrawBehind {
                    // Gridlines + Y-axis labels
                    for (t in 0..Y_TICKS) {
                        val y = gridY[t]
                        drawLine(
                            color = if (t == 0) GRID_BASE_COLOR else GRID_LINE_COLOR,
                            start = Offset(padLeftPx, y),
                            end = Offset(plotRight, y),
                            strokeWidth = gridStrokePx,
                        )
                        drawContext.canvas.nativeCanvas.drawText(
                            yLabels[t],
                            yLabelX,
                            y + axisTextSizePx * 0.35f,
                            yLabelPaint,
                        )
                    }

                    // Dashed horizontal budget line
                    if (hasBudgetLine) {
                        drawLine(
                            color = BUDGET_LINE_COLOR,
                            start = Offset(padLeftPx, budgetY),
                            end = Offset(plotRight, budgetY),
                            strokeWidth = budgetStrokePx,
                            pathEffect = dashEffect,
                        )
                    }

                    if (n == 0) return@onDrawBehind

                    val sel = selectedIdxState.intValue
                    if (sel in 0 until n) {
                        drawRect(
                            color = SELECT_BG_COLOR,
                            topLeft = Offset(padLeftPx + step * sel, padTopPx),
                            size = Size(step, plotH),
                        )
                    }

                    // Draw bars using pre-computed primitive arrays (fast axis-aligned drawRect
                    // when dense, crisp drawRoundRect when wide; zero per-frame layout/path math).
                    for (i in 0 until n) {
                        val kind = barColorKind[i].toInt()
                        val color = when {
                            kind == 0 -> TimPalette.BarEmpty
                            i == sel -> TimPalette.BarSelected
                            kind == 3 -> TimPalette.Danger
                            kind == 2 -> TimPalette.BarToday
                            else -> TimPalette.BarNormal
                        }
                        if (useRoundCorners) {
                            val r = barRadius[i]
                            drawRoundRect(
                                color = color,
                                topLeft = Offset(barLeft[i], barTop[i]),
                                size = Size(barW, barHeight[i]),
                                cornerRadius = CornerRadius(r, r),
                            )
                        } else {
                            drawRect(
                                color = color,
                                topLeft = Offset(barLeft[i], barTop[i]),
                                size = Size(barW, barHeight[i]),
                            )
                        }
                    }

                    // X-axis labels (at most ~9 text draws)
                    var i = 0
                    while (i < n) {
                        val pt = points[i]
                        xLabelPaint.color = if (i == sel || pt.isToday) TEXT_PRIMARY_ARGB else TEXT_MUTED_ARGB
                        drawContext.canvas.nativeCanvas.drawText(pt.dayNum, barCenterX[i], xLabelY, xLabelPaint)
                        i += labelStride
                    }
                    val lastIdx = n - 1
                    if (lastIdx % labelStride != 0) {
                        val pt = points[lastIdx]
                        xLabelPaint.color = if (lastIdx == sel || pt.isToday) TEXT_PRIMARY_ARGB else TEXT_MUTED_ARGB
                        drawContext.canvas.nativeCanvas.drawText(pt.dayNum, barCenterX[lastIdx], xLabelY, xLabelPaint)
                    }
                    if (sel in 0 until n && sel % labelStride != 0 && sel != lastIdx) {
                        xLabelPaint.color = TEXT_PRIMARY_ARGB
                        drawContext.canvas.nativeCanvas.drawText(points[sel].dayNum, barCenterX[sel], xLabelY, xLabelPaint)
                    }
                }
            },
    )
}

@Composable
fun RowUsageBar(
    ratio: Float,
    overBudget: Boolean,
    modifier: Modifier = Modifier,
) {
    val clamped = ratio.coerceIn(0f, 1f)
    val fillColor = if (overBudget) TimPalette.Danger else TimPalette.Accent
    Spacer(
        modifier = modifier
            .height(6.dp)
            .drawBehind {
                val r = 4.dp.toPx()
                val cr = CornerRadius(r, r)
                drawRoundRect(
                    color = TimPalette.GaugeTrack,
                    size = size,
                    cornerRadius = cr,
                )
                if (clamped > 0f) {
                    val fillW = size.width * clamped.coerceAtLeast(0.03f)
                    drawRoundRect(
                        color = fillColor,
                        size = Size(fillW, size.height),
                        cornerRadius = cr,
                    )
                }
            },
    )
}
