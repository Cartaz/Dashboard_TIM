package it.cartaz.dashboardtim

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import it.cartaz.dashboardtim.ui.DashboardViewModel
import it.cartaz.dashboardtim.ui.screens.DashboardScreen
import it.cartaz.dashboardtim.ui.screens.MyTimLoginScreen
import it.cartaz.dashboardtim.ui.screens.SettingsScreen
import it.cartaz.dashboardtim.ui.theme.DashboardTimTheme
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {

    private val viewModel: DashboardViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        handleWidgetIntent(intent)

        setContent {
            DashboardTimTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()

                val csvExportLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.CreateDocument("text/csv"),
                ) { uri ->
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.let(viewModel::exportCsvTo)
                    }
                }

                val dbExportLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
                ) { uri ->
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.let(viewModel::exportDatabaseBackupTo)
                    }
                }

                val dbImportLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    if (uri != null) {
                        contentResolver.openInputStream(uri)?.let(viewModel::importDatabaseBackupFrom)
                    }
                }

                // Refresh local storage whenever activity returns to foreground (e.g. after background sync)
                LaunchedEffect(Unit) {
                    viewModel.refreshFromStorage()
                }

                when {
                    state.showLoginScreen -> {
                        val previousToken = remember { viewModel.currentSavedToken() }
                        MyTimLoginScreen(
                            previousToken = previousToken,
                            onTokensCaptured = viewModel::onWebLoginTokensCaptured,
                            onDismiss = viewModel::onWebLoginDismissed,
                        )
                    }

                    state.showSettings -> {
                        SettingsScreen(
                            state = state,
                            onClose = viewModel::closeSettings,
                            onSave = viewModel::saveSettings,
                            onReconnect = viewModel::openInteractiveLoginFlow,
                            onDisconnect = viewModel::disconnectAccount,
                            onClearArchive = viewModel::clearArchive,
                            onExportDb = {
                                val stamp = LocalDateTime.now()
                                    .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                                dbExportLauncher.launch("dashboard-tim-usage-$stamp.db")
                            },
                            onImportDb = {
                                dbImportLauncher.launch(arrayOf("*/*"))
                            },
                            onValidationError = { title, msg ->
                                viewModel.showToast(title, msg, isError = true)
                            },
                            onInfoToast = { title, msg ->
                                viewModel.showToast(title, msg, isError = false)
                            },
                        )
                    }

                    else -> {
                        DashboardScreen(
                            state = state,
                            onSelectPreset = viewModel::selectPreset,
                            onStepCycle = viewModel::stepCycle,
                            onOpenCustomRange = viewModel::openCustomRangeDialog,
                            onDismissCustomRange = viewModel::dismissCustomRangeDialog,
                            onApplyCustomRange = viewModel::applyCustomRange,
                            onSync = { viewModel.startSync(forceLogin = !state.hasSession) },
                            onCancelSync = viewModel::cancelSync,
                            onExportCsv = {
                                csvExportLauncher.launch(viewModel.suggestedCsvFilename())
                            },
                            onImportDb = {
                                dbImportLauncher.launch(arrayOf("*/*"))
                            },
                            onOpenSettings = viewModel::openSettings,
                            onSetSortMode = viewModel::setSortMode,
                            onToggleHideZero = viewModel::toggleHideZeroDays,
                            onSelectDay = viewModel::selectDay,
                            onDismissToast = viewModel::dismissToast,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleWidgetIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshFromStorage()
    }

    private fun handleWidgetIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_LOGIN, false) == true) {
            intent.removeExtra(EXTRA_OPEN_LOGIN)
            viewModel.openInteractiveLoginFlow()
        }
    }

    companion object {
        const val EXTRA_OPEN_LOGIN = "it.cartaz.dashboardtim.EXTRA_OPEN_LOGIN"
    }
}
