package it.cartaz.dashboardtim.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Canonical Dark Neumorphism visual tokens matching the desktop `suite-ui` + `dashboard-tim-ui`.
 */
object TimPalette {
    val Surface = Color(0xFF141414)
    val SurfaceRaised = Color(0xFF1A1A1A)
    val SurfaceRaisedBottom = Color(0xFF131313)
    val SurfaceInset = Color(0xFF0E0E0E)
    val Accent = Color(0xFFFF6600)
    val Danger = Color(0xFFFF4D3D)
    val Success = Color(0xFF4CC38A)
    val GaugeWarn = Color(0xFFFF8826)

    val TextPrimary = Color(0xFFE1E1E1)
    val TextSecondary = Color(0xFF878787)
    val TextMuted = Color(0xFF636363)
    val Line = Color(0x10FFFFFF)
    val BorderSubtle = Color(0xFF282828)

    val HighlightTop = Color(0x16FFFFFF)
    val ShadowBottom = Color(0x8A000000)
    val InsetDark = Color(0xFF070707)
    val InsetLight = Color(0xFF262626)

    val AccentBorder = Color(0x47FF6600)
    val AccentLine = Color(0x2BFF6600)
    val DangerBorder = Color(0x55FF4D3D)

    val BarNormal = Color(0xFFD95700)
    val BarToday = Color(0xFFFF9147)
    val BarSelected = Color(0xFFFF7B24)
    val BarEmpty = Color(0xFF2A2A2A)

    val GaugeTrack = Color(0xFF1D1D1D)
}

private val DarkColors = darkColorScheme(
    primary = TimPalette.Accent,
    onPrimary = TimPalette.Surface,
    primaryContainer = Color(0xFF2B180B),
    onPrimaryContainer = TimPalette.Accent,
    secondary = TimPalette.TextSecondary,
    onSecondary = TimPalette.Surface,
    background = TimPalette.Surface,
    onBackground = TimPalette.TextPrimary,
    surface = TimPalette.SurfaceRaised,
    onSurface = TimPalette.TextPrimary,
    surfaceVariant = TimPalette.SurfaceInset,
    onSurfaceVariant = TimPalette.TextSecondary,
    error = TimPalette.Danger,
    onError = Color.White,
    outline = Color(0xFF2E2E2E),
)

@Composable
fun DashboardTimTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content,
    )
}
