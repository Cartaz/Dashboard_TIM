package it.cartaz.dashboardtim.ui.screens

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import it.cartaz.dashboardtim.core.AppSettings
import it.cartaz.dashboardtim.core.TimDefaults
import it.cartaz.dashboardtim.core.VolumeParser
import it.cartaz.dashboardtim.ui.DashboardUiState
import it.cartaz.dashboardtim.ui.components.NeuChip
import it.cartaz.dashboardtim.ui.components.NeuInsetCard
import it.cartaz.dashboardtim.ui.components.NeuRaisedCard
import it.cartaz.dashboardtim.ui.theme.TimPalette
import it.cartaz.dashboardtim.widget.MonthlyUsageWidgetProvider
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: DashboardUiState,
    onClose: () -> Unit,
    onSave: (AppSettings) -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    onClearArchive: () -> Unit,
    onExportDb: () -> Unit,
    onImportDb: () -> Unit,
    onValidationError: (String, String) -> Unit,
    onInfoToast: (String, String) -> Unit,
) {
    BackHandler(onBack = onClose)

    val context = LocalContext.current
    var limitText by remember(state.settings) {
        mutableStateOf(formatLimitInput(state.settings.monthlyLimitGb))
    }
    var renewalText by remember(state.settings) {
        mutableStateOf(state.settings.renewalDay.toString())
    }
    var autoDetectRenewal by remember(state.settings) {
        mutableStateOf(state.settings.autoDetectRenewalDay)
    }
    var syncHistory by remember(state.settings) {
        mutableStateOf(state.settings.syncHistoryMonths)
    }
    var activeMsisdn by remember(state.settings, state.msisdn) {
        mutableStateOf(state.msisdn.ifEmpty { state.settings.activeMsisdn })
    }
    var autoSyncHours by remember(state.settings) {
        mutableIntStateOf(state.settings.autoSyncIntervalHours)
    }
    var confirmClear by remember { mutableStateOf(false) }

    fun submitSave() {
        val parsedLimit = limitText.trim().replace(',', '.').toDoubleOrNull()
        if (parsedLimit == null ||
            parsedLimit < TimDefaults.MIN_MONTHLY_LIMIT_GB ||
            parsedLimit > TimDefaults.MAX_MONTHLY_LIMIT_GB
        ) {
            onValidationError("Soglia non valida", "Inserisci un numero di GB tra 1 e 10000.")
            return
        }
        val parsedRenewal = renewalText.trim().toIntOrNull()
        if (parsedRenewal == null || parsedRenewal !in 1..31) {
            onValidationError("Giorno di rinnovo non valido", "Inserisci un giorno tra 1 e 31.")
            return
        }
        onSave(
            AppSettings(
                monthlyLimitGb = parsedLimit,
                renewalDay = parsedRenewal,
                autoDetectRenewalDay = autoDetectRenewal,
                syncHistoryMonths = syncHistory,
                activeMsisdn = activeMsisdn,
                autoSyncIntervalHours = autoSyncHours,
            ),
        )
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = TimPalette.TextPrimary,
        unfocusedTextColor = TimPalette.TextPrimary,
        focusedContainerColor = TimPalette.SurfaceInset,
        unfocusedContainerColor = TimPalette.SurfaceInset,
        focusedBorderColor = TimPalette.Accent,
        unfocusedBorderColor = Color(0xFF282828),
        cursorColor = TimPalette.Accent,
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TimPalette.Surface)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top App Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Indietro",
                    tint = TimPalette.TextPrimary,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "PREFERENZE",
                    color = TimPalette.TextMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                )
                Text(
                    text = "Impostazioni",
                    color = TimPalette.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            NeuChip(
                label = "Salva",
                selected = false,
                accent = true,
                onClick = ::submitSave,
            )
            Spacer(modifier = Modifier.width(6.dp))
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Card 1: Monthly limit & Renewal day
            NeuRaisedCard(radius = 22.dp, contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "SOGLIA MENSILE (GB)",
                                color = TimPalette.TextMuted,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = limitText,
                                onValueChange = { limitText = it },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                colors = fieldColors,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "GIORNO RINNOVO (1–31)",
                                color = TimPalette.TextMuted,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = renewalText,
                                onValueChange = { renewalText = it },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                colors = fieldColors,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    HorizontalDivider(color = TimPalette.Line)

                    SettingToggleRow(
                        title = "Rileva giorno di rinnovo",
                        subtitle = "Lascialo spento se l'offerta dati si rinnova in un giorno diverso dalla linea.",
                        checked = autoDetectRenewal,
                        onCheckedChange = { autoDetectRenewal = it },
                    )

                    HorizontalDivider(color = TimPalette.Line)

                    SettingToggleRow(
                        title = "Sincronizza anche i 2 mesi precedenti",
                        subtitle = "Scarica PROF16, PROF17 e PROF18 per coprire cicli a cavallo di più mesi.",
                        checked = syncHistory,
                        onCheckedChange = { syncHistory = it },
                    )
                }
            }

            // Card 2: Widget & Background Sync
            NeuRaisedCard(radius = 22.dp, contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Widgets,
                            contentDescription = null,
                            tint = TimPalette.Accent,
                        )
                        Text(
                            text = "WIDGET HOME & AGGIORNAMENTO",
                            color = TimPalette.TextMuted,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                        )
                    }

                    NeuChip(
                        label = "Aggiungi widget alla schermata Home",
                        selected = false,
                        accent = true,
                        onClick = {
                            val manager = AppWidgetManager.getInstance(context)
                            val provider = ComponentName(context, MonthlyUsageWidgetProvider::class.java)
                            if (manager.isRequestPinAppWidgetSupported) {
                                manager.requestPinAppWidget(provider, null, null)
                            } else {
                                onInfoToast(
                                    "Aggiungi dalla Home",
                                    "Tieni premuto sulla Home del Pixel → Widget → Dashboard TIM.",
                                )
                            }
                        },
                    )

                    HorizontalDivider(color = TimPalette.Line)

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Aggiornamento automatico in background",
                            color = TimPalette.TextPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Aggiorna i dati e il widget automaticamente quando la connessione è attiva.",
                            color = TimPalette.TextSecondary,
                            fontSize = 11.5.sp,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (hours in TimDefaults.ALLOWED_AUTO_SYNC_HOURS) {
                                val label = if (hours == 0) "Disattivo" else "Ogni ${hours}h"
                                NeuChip(
                                    label = label,
                                    selected = autoSyncHours == hours,
                                    onClick = { autoSyncHours = hours },
                                )
                            }
                        }
                    }
                }
            }

            // Card 3: Multi-SIM Selector (if > 1 line)
            if (state.simLines.size > 1) {
                NeuRaisedCard(radius = 22.dp, contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "LINEA ATTIVA",
                            color = TimPalette.TextMuted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (line in state.simLines) {
                                NeuChip(
                                    label = VolumeParser.formatMsisdn(line.msisdn),
                                    selected = line.msisdn == activeMsisdn,
                                    onClick = { activeMsisdn = line.msisdn },
                                )
                            }
                        }
                    }
                }
            }

            // Card 4: Account MyTIM & Local SQLite Archive
            NeuRaisedCard(radius = 22.dp, contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val msisdnFmt = if (state.msisdn.isEmpty()) {
                        "Nessuna linea collegata"
                    } else {
                        VolumeParser.formatMsisdn(state.msisdn)
                    }
                    val sessSuffix = if (state.hasSession) {
                        " · Sessione salvata"
                    } else {
                        " · Accesso richiesto"
                    }
                    Text(
                        text = "ACCOUNT MYTIM & ARCHIVIO",
                        color = TimPalette.TextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp,
                    )
                    Text(
                        text = "$msisdnFmt$sessSuffix",
                        color = TimPalette.TextSecondary,
                        fontSize = 12.5.sp,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        NeuChip(
                            label = "Riconnetti MyTIM",
                            selected = false,
                            accent = true,
                            enabled = !state.syncing,
                            onClick = onReconnect,
                        )
                        NeuChip(
                            label = "Scollega sessione",
                            selected = false,
                            enabled = !state.syncing,
                            onClick = onDisconnect,
                        )
                    }

                    HorizontalDivider(color = TimPalette.Line)

                    NeuInsetCard(radius = 14.dp, contentPadding = PaddingValues(12.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Archivio SQLite compatibile con PC",
                                color = TimPalette.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "Puoi importare il file usage.db dalla versione Linux o salvare una copia di sicurezza.",
                                color = TimPalette.TextSecondary,
                                fontSize = 11.5.sp,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                NeuChip(
                                    label = "Importa .db",
                                    selected = false,
                                    enabled = !state.syncing,
                                    onClick = onImportDb,
                                )
                                NeuChip(
                                    label = "Esporta .db",
                                    selected = false,
                                    enabled = !state.syncing && state.hasData,
                                    onClick = onExportDb,
                                )
                                NeuChip(
                                    label = if (confirmClear) "Tocca per confermare" else "Svuota archivio",
                                    selected = false,
                                    danger = true,
                                    enabled = !state.syncing && state.hasData,
                                    onClick = {
                                        if (confirmClear) {
                                            confirmClear = false
                                            onClearArchive()
                                        } else {
                                            confirmClear = true
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = TimPalette.TextPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = TimPalette.TextSecondary,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = TimPalette.Surface,
                checkedTrackColor = TimPalette.Accent,
                uncheckedThumbColor = TimPalette.TextSecondary,
                uncheckedTrackColor = TimPalette.SurfaceInset,
                uncheckedBorderColor = Color(0xFF333333),
            ),
        )
    }
}

private fun formatLimitInput(limitGb: Double): String {
    val rounded = Math.round(limitGb)
    return if (kotlin.math.abs(limitGb - rounded) < 1e-6) {
        rounded.toString()
    } else {
        String.format(Locale.US, "%.2f", limitGb)
    }
}
