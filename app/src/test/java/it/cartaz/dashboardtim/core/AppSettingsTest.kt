package it.cartaz.dashboardtim.core

import org.junit.Assert.assertEquals
import org.junit.Test

class AppSettingsTest {

    @Test
    fun settingsRoundTripAndNormalizationClampsInvalidValues() {
        val original = AppSettings(
            monthlyLimitGb = 250.5,
            renewalDay = 18,
            autoDetectRenewalDay = false,
            syncHistoryMonths = false,
            activeMsisdn = " 3330000000 ",
            autoSyncIntervalHours = 6,
        )
        val restored = AppSettings.fromJsonStr(original.toJsonStr())
        assertEquals(original.normalized(), restored)
        assertEquals("3330000000", restored.activeMsisdn)

        val clamped = AppSettings(
            monthlyLimitGb = 0.25,
            renewalDay = 99,
            autoSyncIntervalHours = 7,
        ).normalized()
        assertEquals(TimDefaults.MIN_MONTHLY_LIMIT_GB, clamped.monthlyLimitGb, 1e-6)
        assertEquals(31, clamped.renewalDay)
        assertEquals(TimDefaults.DEFAULT_AUTO_SYNC_HOURS, clamped.autoSyncIntervalHours)

        val nonFinite = AppSettings(monthlyLimitGb = Double.NaN, renewalDay = 0).normalized()
        assertEquals(TimDefaults.DEFAULT_MONTHLY_LIMIT_GB, nonFinite.monthlyLimitGb, 1e-6)
        assertEquals(1, nonFinite.renewalDay)
    }

    @Test
    fun fromJsonStrIgnoresUnknownKeysAndRecoversFromMalformedJson() {
        val parsed = AppSettings.fromJsonStr(
            """{"monthly_limit_gb":123.456,"renewal_day":5,"unknown_key":[1,2],"auto_sync_interval_hours":"bad"}""",
        )
        assertEquals(123.46, parsed.monthlyLimitGb, 1e-6)
        assertEquals(5, parsed.renewalDay)
        assertEquals(TimDefaults.DEFAULT_AUTO_SYNC_HOURS, parsed.autoSyncIntervalHours)

        assertEquals(AppSettings(), AppSettings.fromJsonStr("{not-valid-json"))
        assertEquals(AppSettings(), AppSettings.fromJsonStr("[1,2,3]"))
    }
}
