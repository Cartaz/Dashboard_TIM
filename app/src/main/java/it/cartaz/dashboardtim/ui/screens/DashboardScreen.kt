package it.cartaz.dashboardtim.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import it.cartaz.dashboardtim.ui.components.AppIcons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import it.cartaz.dashboardtim.R
import it.cartaz.dashboardtim.core.ChartPoint
import it.cartaz.dashboardtim.core.DailyRowItem
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.PeriodPhase
import it.cartaz.dashboardtim.core.PeriodSummary
import it.cartaz.dashboardtim.core.PresetMode
import it.cartaz.dashboardtim.core.SortMode
import it.cartaz.dashboardtim.core.VolumeParser
import it.cartaz.dashboardtim.ui.DashboardUiState
import it.cartaz.dashboardtim.ui.ToastBanner
import it.cartaz.dashboardtim.ui.components.DailyBarChartCanvas
import it.cartaz.dashboardtim.ui.components.DashboardLogoMark
import it.cartaz.dashboardtim.ui.components.NeuChip
import it.cartaz.dashboardtim.ui.components.NeuInsetCard
import it.cartaz.dashboardtim.ui.components.NeuRaisedCard
import it.cartaz.dashboardtim.ui.components.RowUsageBar
import it.cartaz.dashboardtim.ui.components.SectionEyebrow
import it.cartaz.dashboardtim.ui.components.UsageGaugeCanvas
import it.cartaz.dashboardtim.ui.components.neuTextFieldColors
import it.cartaz.dashboardtim.ui.theme.TimPalette
import kotlinx.coroutines.delay
import java.time.LocalDate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    state: DashboardUiState,
    onSelectPreset: (PresetMode, Int) -> Unit,
    onStepCycle: (Int) -> Unit,
    onOpenCustomRange: () -> Unit,
    onDismissCustomRange: () -> Unit,
    onApplyCustomRange: (String, String) -> Unit,
    onSync: () -> Unit,
    onCancelSync: () -> Unit,
    onExportCsv: () -> Unit,
    onImportDb: () -> Unit,
    onOpenSettings: () -> Unit,
    onSetSortMode: (SortMode) -> Unit,
    onToggleHideZero: () -> Unit,
    onSelectDay: (String) -> Unit,
    onDismissToast: (Long) -> Unit,
) {
    var pulledToRefresh by remember { mutableStateOf(false) }
    LaunchedEffect(state.syncing) {
        if (!state.syncing) pulledToRefresh = false
    }
    val isStale = state.isStale()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TimPalette.Surface)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        if (state.initialLoadDone) {
            PullToRefreshBox(
                isRefreshing = pulledToRefresh && state.syncing,
                onRefresh = {
                    pulledToRefresh = true
                    onSync()
                },
                modifier = Modifier.fillMaxSize(),
            ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 14.dp,
                    end = 14.dp,
                    top = 10.dp,
                    bottom = 28.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Header
                item(key = "header") {
                    HeaderCard(
                        storageError = state.storageError,
                        syncing = state.syncing,
                        syncStatusText = state.syncStatusText,
                        msisdn = state.msisdn,
                        lastSyncAt = state.lastSyncAt,
                        hasData = state.hasData,
                        isStale = isStale,
                        onSync = onSync,
                        onCancelSync = onCancelSync,
                        onExportCsv = onExportCsv,
                        onOpenSettings = onOpenSettings,
                    )
                }

                // Period presets strip
                item(key = "presets") {
                    PresetStrip(
                        presetMode = state.presetMode,
                        cycleOffset = state.cycleOffset,
                        onSelectPreset = onSelectPreset,
                        onOpenCustomRange = onOpenCustomRange,
                    )
                }

                // Cycle range bar
                item(key = "range_bar") {
                    RangeNavigationBar(
                        startDate = state.startDate,
                        endDate = state.endDate,
                        renewalDay = state.settings.renewalDay,
                        onStepCycle = onStepCycle,
                    )
                }

                if (!state.hasData) {
                    item(key = "welcome") {
                        WelcomeCard(
                            hasSession = state.hasSession,
                            syncing = state.syncing,
                            onConnect = onSync,
                            onImportDb = onImportDb,
                        )
                    }
                } else {
                    // Hero Gauge Card
                    item(key = "gauge") {
                        GaugeCard(summary = state.summary)
                    }

                    // 2x2 KPI Grid Card
                    item(key = "kpis") {
                        KpiGridCard(
                            summary = state.summary,
                            isCycle = state.presetMode == PresetMode.CYCLE,
                            isStale = isStale,
                            firstDataDate = state.dataBounds.first,
                            lastDataDate = state.dataBounds.second,
                            totalMovementsCount = state.totalMovementsCount,
                            lastRenewalLabel = state.lastRenewalLabel,
                        )
                    }

                    // Daily Bar Chart Card
                    item(key = "chart") {
                        ChartCard(
                            chartPoints = state.chartPoints,
                            dailyBudgetGb = state.summary.idealDailyBudgetGb(),
                            selectedDayIso = state.selectedDayIso,
                            onSelectDay = onSelectDay,
                        )
                    }

                    // Daily Detail Header
                    item(key = "daily_header") {
                        DailyListHeaderCard(
                            totalDays = state.summary.totalDays,
                            totalBlocks = state.summary.totalBlocks,
                            sortMode = state.sortMode,
                            hideZeroDays = state.hideZeroDays,
                            onSetSortMode = onSetSortMode,
                            onToggleHideZero = onToggleHideZero,
                        )
                    }

                    // Daily Detail Rows
                    items(
                        items = state.rows,
                        key = { it.isoDate },
                        contentType = { "daily_row" },
                    ) { row ->
                        DailyRowCard(
                            item = row,
                            selected = state.selectedDayIso == row.isoDate,
                            onClick = { onSelectDay(row.isoDate) },
                        )
                    }
                }
            }
        }
        }

        // Custom Date Range Dialog
        if (state.showCustomRangeDialog) {
            CustomRangeDialog(
                initialStart = DateRanges.formatDateIt(state.startDate),
                initialEnd = DateRanges.formatDateIt(state.endDate),
                onDismiss = onDismissCustomRange,
                onApply = onApplyCustomRange,
            )
        }

        // Toast Banner
        val toast = state.toast
        LaunchedEffect(toast?.id) {
            if (toast != null) {
                delay(4200L)
                onDismissToast(toast.id)
            }
        }
        AnimatedVisibility(
            visible = toast != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            if (toast != null) {
                ToastCard(
                    toast = toast,
                    onDismiss = { onDismissToast(toast.id) },
                )
            }
        }
    }
}

@Composable
private fun HeaderCard(
    storageError: String?,
    syncing: Boolean,
    syncStatusText: String,
    msisdn: String,
    lastSyncAt: String,
    hasData: Boolean,
    isStale: Boolean,
    onSync: () -> Unit,
    onCancelSync: () -> Unit,
    onExportCsv: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val subtitle = when {
        storageError != null -> storageError
        syncing && syncStatusText.isNotEmpty() -> syncStatusText
        msisdn.isEmpty() -> "Collega il tuo account MyTIM"
        lastSyncAt.isNotEmpty() ->
            "${VolumeParser.formatMsisdn(msisdn)} · Agg. $lastSyncAt"
        else -> VolumeParser.formatMsisdn(msisdn)
    }
    val subtitleColor = when {
        storageError != null -> TimPalette.Danger
        syncing -> TimPalette.Accent
        isStale -> TimPalette.GaugeWarn
        else -> TimPalette.TextSecondary
    }

    NeuRaisedCard(radius = 22.dp, contentPadding = PaddingValues(14.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NeuInsetCard(
                    radius = 13.dp,
                    selected = true,
                    contentPadding = PaddingValues(6.dp),
                    modifier = Modifier.size(42.dp),
                ) {
                    DashboardLogoMark(modifier = Modifier.fillMaxSize())
                }

                Spacer(modifier = Modifier.width(10.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        color = TimPalette.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Text(
                        text = subtitle,
                        color = subtitleColor,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (syncing) {
                    IconButton(onClick = onCancelSync) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Annulla",
                            tint = TimPalette.Danger,
                        )
                    }
                } else {
                    IconButton(onClick = onSync) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Aggiorna",
                            tint = if (hasData) TimPalette.TextPrimary else TimPalette.Accent,
                        )
                    }
                }

                if (hasData) {
                    IconButton(onClick = onExportCsv) {
                        Icon(
                            imageVector = AppIcons.Download,
                            contentDescription = "Esporta CSV",
                            tint = TimPalette.TextSecondary,
                        )
                    }
                }

                IconButton(onClick = onOpenSettings) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Impostazioni",
                        tint = TimPalette.Accent,
                    )
                }
            }

            if (syncing) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = TimPalette.Accent,
                    trackColor = TimPalette.SurfaceInset,
                )
            }
        }
    }
}

@Composable
private fun PresetStrip(
    presetMode: PresetMode,
    cycleOffset: Int,
    onSelectPreset: (PresetMode, Int) -> Unit,
    onOpenCustomRange: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        NeuChip(
            label = "Ciclo attivo",
            selected = presetMode == PresetMode.CYCLE && cycleOffset == 0,
            onClick = { onSelectPreset(PresetMode.CYCLE, 0) },
        )
        NeuChip(
            label = "Ciclo prec.",
            selected = presetMode == PresetMode.CYCLE && cycleOffset == -1,
            onClick = { onSelectPreset(PresetMode.CYCLE, -1) },
        )
        NeuChip(
            label = "Ultimi 30 gg",
            selected = presetMode == PresetMode.LAST_30,
            onClick = { onSelectPreset(PresetMode.LAST_30, 0) },
        )
        NeuChip(
            label = "Mese corr.",
            selected = presetMode == PresetMode.MONTH_CURR,
            onClick = { onSelectPreset(PresetMode.MONTH_CURR, 0) },
        )
        NeuChip(
            label = "Mese scorso",
            selected = presetMode == PresetMode.MONTH_PREV,
            onClick = { onSelectPreset(PresetMode.MONTH_PREV, 0) },
        )
        NeuChip(
            label = "Dal – Al",
            selected = presetMode == PresetMode.CUSTOM,
            onClick = onOpenCustomRange,
        )
    }
}

@Composable
private fun RangeNavigationBar(
    startDate: LocalDate,
    endDate: LocalDate,
    renewalDay: Int,
    onStepCycle: (Int) -> Unit,
) {
    val rangeLabel = remember(startDate, endDate) { DateRanges.formatRangeLabelIt(startDate, endDate) }
    NeuRaisedCard(radius = 18.dp, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(
                onClick = { onStepCycle(-1) },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                    contentDescription = "Ciclo precedente",
                    tint = TimPalette.TextSecondary,
                )
            }

            NeuInsetCard(
                radius = 12.dp,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                modifier = Modifier.weight(1f),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = rangeLabel,
                        color = TimPalette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "Giorno $renewalDay",
                        color = TimPalette.TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            IconButton(
                onClick = { onStepCycle(1) },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "Ciclo successivo",
                    tint = TimPalette.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun WelcomeCard(
    hasSession: Boolean,
    syncing: Boolean,
    onConnect: () -> Unit,
    onImportDb: () -> Unit,
) {
    NeuRaisedCard(
        radius = 26.dp,
        accentRim = true,
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 28.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NeuInsetCard(
                radius = 20.dp,
                selected = true,
                contentPadding = PaddingValues(12.dp),
                modifier = Modifier.size(72.dp),
            ) {
                DashboardLogoMark(modifier = Modifier.fillMaxSize())
            }

            Text(
                text = if (hasSession) {
                    "Nessun consumo in archivio"
                } else {
                    "Collega il tuo account MyTIM"
                },
                color = TimPalette.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )

            Text(
                text = "Si aprirà mytim.tim.it direttamente nell'app per accedere in sicurezza (nessuna password salvata). I blocchi da 192 MB verranno raggruppati giorno per giorno e mostrati anche nel widget sulla Home.",
                color = TimPalette.TextSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                textAlign = TextAlign.Center,
            )

            Spacer(modifier = Modifier.height(4.dp))

            NeuChip(
                label = when {
                    syncing -> "Accesso in corso…"
                    hasSession -> "Scarica i consumi"
                    else -> "Accedi a MyTIM e sincronizza"
                },
                selected = false,
                accent = true,
                enabled = !syncing,
                onClick = onConnect,
            )

            TextButton(onClick = onImportDb, enabled = !syncing) {
                Text(
                    text = "Hai già lo storico sul PC? Importa usage.db",
                    color = TimPalette.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun GaugeCard(summary: PeriodSummary) {
    val isOver = summary.isOverLimit()
    val remPct = summary.remainingPercent()
    val limitTxt = VolumeParser.formatGb(summary.limitGb, 0)

    val (eyebrow, mainLabel, caption) = if (isOver) {
        Triple(
            "OLTRE SOGLIA",
            "+${VolumeParser.formatGb(summary.overLimitGb(), 2)}",
            "0 GB rimasti su $limitTxt",
        )
    } else {
        Triple(
            "RIMASTI",
            VolumeParser.formatGb(summary.remainingGb(), 2),
            "rimasti su $limitTxt",
        )
    }
    val pctText = "${VolumeParser.formatPercentIt(remPct)} rimasto"

    NeuRaisedCard(radius = 26.dp, contentPadding = PaddingValues(18.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    SectionEyebrow(text = "SOGLIA GIGA", letterSpacing = 1.sp)
                    Text(
                        text = "Giga rimanenti",
                        color = TimPalette.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = limitTxt,
                    color = if (isOver) TimPalette.Danger else TimPalette.TextSecondary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(225.dp),
                contentAlignment = Alignment.Center,
            ) {
                UsageGaugeCanvas(
                    remainingPercent = remPct.toFloat(),
                    overLimit = isOver,
                    modifier = Modifier.size(225.dp),
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(top = 18.dp),
                ) {
                    SectionEyebrow(
                        text = eyebrow,
                        color = if (isOver) TimPalette.Danger else TimPalette.TextMuted,
                        letterSpacing = 1.sp,
                    )
                    Text(
                        text = mainLabel,
                        color = if (isOver) TimPalette.Danger else TimPalette.TextPrimary,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = caption,
                        color = TimPalette.TextSecondary,
                        fontSize = 12.sp,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    NeuInsetCard(
                        radius = 12.dp,
                        danger = isOver,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = pctText,
                            color = if (isOver) TimPalette.Danger else TimPalette.Accent,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KpiGridCard(
    summary: PeriodSummary,
    isCycle: Boolean,
    isStale: Boolean,
    firstDataDate: LocalDate?,
    lastDataDate: LocalDate?,
    totalMovementsCount: Long,
    lastRenewalLabel: String,
) {
    val isOver = summary.isOverLimit()
    val projOver = isCycle && summary.elapsedDays > 0 && summary.projectedTotalGb() > summary.limitGb

    val avgVal = "${VolumeParser.formatGb(summary.avgDailyGb(), 2)}/g"
    val budgetSub = "Budget: ${VolumeParser.formatGb(summary.idealDailyBudgetGb(), 2)}/g"

    val (allowVal, allowSub) = when {
        !isCycle -> "—" to "Solo per i cicli"
        summary.phase == PeriodPhase.PAST -> "Periodo concluso" to "${summary.totalDays} giorni totali"
        else -> {
            val sub = when {
                summary.remainingDays == 1 -> "per l'ultimo giorno"
                isStale && summary.elapsedDays > 0 ->
                    "${summary.remainingDays} gg dopo il ${DateRanges.formatDateShortIt(summary.dataThrough)}"
                else -> "per i prossimi ${summary.remainingDays} giorni"
            }
            val value = if (isOver) {
                "Soglia superata"
            } else {
                "${VolumeParser.formatGb(summary.dailyAllowanceRemainingGb(), 2)}/g"
            }
            value to sub
        }
    }

    val (projVal, projSub) = when {
        !isCycle -> "—" to "Solo per i cicli"
        summary.elapsedDays <= 0 -> "—" to "Nessun dato nel ciclo"
        else -> "~${VolumeParser.formatGb(summary.projectedTotalGb(), 1)}" to if (projOver) {
            "Ritmo sopra soglia"
        } else {
            "Entro i ${VolumeParser.formatGb(summary.limitGb, 0)}"
        }
    }

    val (peakVal, peakSub) = summary.peakDay?.let { p ->
        VolumeParser.formatGb(p.totalGb(), 2) to DateRanges.formatDateShortIt(p.day)
    } ?: ("—" to "Nessun dato nel periodo")

    val archiveText = if (firstDataDate != null && lastDataDate != null) {
        "Archivio: ${DateRanges.formatDateIt(firstDataDate)} – ${DateRanges.formatDateIt(lastDataDate)} · ${
            VolumeParser.formatIntIt(totalMovementsCount)
        } blocchi"
    } else {
        "Archivio locale vuoto"
    }

    NeuRaisedCard(radius = 26.dp, contentPadding = PaddingValues(16.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                KpiTile(
                    eyebrow = "MEDIA / GIORNO",
                    value = avgVal,
                    valueColor = TimPalette.TextPrimary,
                    subtitle = budgetSub,
                    subtitleColor = TimPalette.TextSecondary,
                    danger = false,
                    modifier = Modifier.weight(1f),
                )
                KpiTile(
                    eyebrow = "MARGINE / GIORNO",
                    value = allowVal,
                    valueColor = if (isOver) TimPalette.Danger else TimPalette.Accent,
                    subtitle = allowSub,
                    subtitleColor = TimPalette.TextSecondary,
                    danger = isOver,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                KpiTile(
                    eyebrow = "PROIEZIONE CICLO",
                    value = projVal,
                    valueColor = if (projOver) TimPalette.Danger else TimPalette.TextPrimary,
                    subtitle = projSub,
                    subtitleColor = when {
                        projOver -> TimPalette.Danger
                        isCycle && summary.elapsedDays > 0 -> TimPalette.Success
                        else -> TimPalette.TextSecondary
                    },
                    danger = projOver,
                    modifier = Modifier.weight(1f),
                )
                KpiTile(
                    eyebrow = "PICCO GIORNALIERO",
                    value = peakVal,
                    valueColor = TimPalette.TextPrimary,
                    subtitle = peakSub,
                    subtitleColor = TimPalette.TextSecondary,
                    danger = false,
                    modifier = Modifier.weight(1f),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = archiveText,
                    color = TimPalette.TextMuted,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (lastRenewalLabel.isNotEmpty()) {
                    Text(
                        text = "Ultimo rinnovo: $lastRenewalLabel",
                        color = TimPalette.TextMuted,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun KpiTile(
    eyebrow: String,
    value: String,
    valueColor: Color,
    subtitle: String,
    subtitleColor: Color,
    danger: Boolean,
    modifier: Modifier = Modifier,
) {
    NeuInsetCard(
        radius = 16.dp,
        danger = danger,
        contentPadding = PaddingValues(12.dp),
        modifier = modifier,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            SectionEyebrow(
                text = eyebrow,
                fontSize = 9.5.sp,
                letterSpacing = 0.7.sp,
                maxLines = 1,
            )
            Text(
                text = value,
                color = valueColor,
                fontSize = 16.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                color = subtitleColor,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChartCard(
    chartPoints: List<ChartPoint>,
    dailyBudgetGb: Double,
    selectedDayIso: String,
    onSelectDay: (String) -> Unit,
) {
    val budgetLabel = remember(dailyBudgetGb) { "${VolumeParser.formatGb(dailyBudgetGb, 2)}/g" }
    NeuRaisedCard(radius = 26.dp, contentPadding = PaddingValues(16.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    SectionEyebrow(text = "ANDAMENTO GIORNALIERO", letterSpacing = 1.sp)
                    Text(
                        text = "Consumo giorno per giorno",
                        color = TimPalette.TextPrimary,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = "Budget $budgetLabel",
                    color = TimPalette.Accent.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            DailyBarChartCanvas(
                points = chartPoints,
                dailyBudgetGb = dailyBudgetGb,
                selectedIso = selectedDayIso,
                onSelectDay = onSelectDay,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun DailyListHeaderCard(
    totalDays: Int,
    totalBlocks: Long,
    sortMode: SortMode,
    hideZeroDays: Boolean,
    onSetSortMode: (SortMode) -> Unit,
    onToggleHideZero: () -> Unit,
) {
    val meta = remember(totalDays, totalBlocks) {
        "$totalDays giorni · ${VolumeParser.formatIntIt(totalBlocks)} blocchi TIM"
    }

    NeuRaisedCard(radius = 22.dp, contentPadding = PaddingValues(14.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column {
                SectionEyebrow(text = "DETTAGLIO GIORNALIERO", letterSpacing = 1.sp)
                Text(
                    text = meta,
                    color = TimPalette.TextSecondary,
                    fontSize = 12.sp,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NeuChip(
                    label = "Recenti",
                    selected = sortMode == SortMode.DATE_DESC,
                    onClick = { onSetSortMode(SortMode.DATE_DESC) },
                )
                NeuChip(
                    label = "Cronologico",
                    selected = sortMode == SortMode.DATE_ASC,
                    onClick = { onSetSortMode(SortMode.DATE_ASC) },
                )
                NeuChip(
                    label = "Più alti",
                    selected = sortMode == SortMode.USAGE_DESC,
                    onClick = { onSetSortMode(SortMode.USAGE_DESC) },
                )
                NeuChip(
                    label = if (hideZeroDays) "Mostra 0 GB" else "Solo attivi",
                    selected = hideZeroDays,
                    onClick = onToggleHideZero,
                )
            }
        }
    }
}

@Composable
private fun DailyRowCard(
    item: DailyRowItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val volColor = when {
        item.ratio <= 0f -> TimPalette.TextMuted
        item.overBudget -> TimPalette.Danger
        else -> TimPalette.TextPrimary
    }

    NeuInsetCard(
        radius = 14.dp,
        selected = selected || item.isToday,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 11.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = item.dateLabel,
                        color = if (item.isToday || selected) TimPalette.Accent else TimPalette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = if (item.isToday || selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                    if (item.isPeak) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(TimPalette.Danger),
                        )
                    }
                }
                Text(
                    text = item.blocksLabel,
                    color = TimPalette.TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = item.formattedVolume,
                    color = volColor,
                    fontSize = 13.5.sp,
                    fontWeight = if (item.ratio > 0f) FontWeight.Bold else FontWeight.Normal,
                )
            }
            RowUsageBar(
                ratio = item.ratio,
                overBudget = item.overBudget,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CustomRangeDialog(
    initialStart: String,
    initialEnd: String,
    onDismiss: () -> Unit,
    onApply: (String, String) -> Unit,
) {
    var fromText by remember { mutableStateOf(initialStart) }
    var toText by remember { mutableStateOf(initialEnd) }

    val fieldColors = neuTextFieldColors()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TimPalette.SurfaceRaised,
        title = {
            Text(
                text = "Intervallo personalizzato",
                color = TimPalette.TextPrimary,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Inserisci le date in formato GG/MM/AAAA (es. 15/11/2026).",
                    color = TimPalette.TextSecondary,
                    fontSize = 12.sp,
                )
                OutlinedTextField(
                    value = fromText,
                    onValueChange = { fromText = it },
                    label = { Text("Dal", color = TimPalette.TextSecondary) },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = toText,
                    onValueChange = { toText = it },
                    label = { Text("Al", color = TimPalette.TextSecondary) },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(fromText, toText) }) {
                Text("Applica", color = TimPalette.Accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Annulla", color = TimPalette.TextSecondary)
            }
        },
    )
}

@Composable
private fun ToastCard(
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
