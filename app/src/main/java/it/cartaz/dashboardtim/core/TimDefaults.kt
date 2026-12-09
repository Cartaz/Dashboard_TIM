package it.cartaz.dashboardtim.core

object AppMeta {
    const val NAME = "dashboard-tim"
    const val DISPLAY_NAME = "Dashboard TIM"
    const val VERSION = "2.0.1"
}

object TimDefaults {
    const val API_BASE_URL = "https://api.tim.it"
    const val MYTIM_TRAFFIC_URL = "https://mytim.tim.it/it/estratto-conto.html#/traffico"
    const val MYTIM_ORIGIN = "https://mytim.tim.it"
    const val MYTIM_HOST = "mytim.tim.it"

    const val REQUEST_TIMEOUT_SECONDS = 30L
    const val CONNECT_TIMEOUT_SECONDS = 10L
    const val LOGIN_TIMEOUT_SECONDS = 300L
    const val SILENT_REFRESH_TIMEOUT_SECONDS = 20L

    /**
     * Temporal profiles exposed by MyTIM's Movimenti > Traffico:
     * PROF16 = last 30 days, PROF17 = previous month, PROF18 = two months ago.
     */
    val DEFAULT_PROFILES = listOf("PROF16", "PROF17", "PROF18")
    val QUICK_PROFILES = listOf("PROF16")

    const val DEFAULT_MONTHLY_LIMIT_GB = 600.0
    const val MIN_MONTHLY_LIMIT_GB = 1.0
    const val MAX_MONTHLY_LIMIT_GB = 10_000.0
    const val DEFAULT_RENEWAL_DAY = 1
    const val MAX_RANGE_DAYS = 366

    const val BYTES_PER_KB = 1024L
    const val BYTES_PER_MB = 1024L * 1024L
    const val BYTES_PER_GB = 1024L * 1024L * 1024L
    const val BYTES_PER_TB = 1024L * 1024L * 1024L * 1024L

    const val USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    const val DEFAULT_AUTO_SYNC_HOURS = 6
    val ALLOWED_AUTO_SYNC_HOURS = listOf(0, 3, 6, 12, 24)
}
