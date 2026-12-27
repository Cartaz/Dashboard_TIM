package it.cartaz.dashboardtim.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetRenderCacheKeyTest {

    @Test
    fun gaugeKeyNormalizesNegativeZero() {
        val pos = MonthlyUsageWidgetProvider.GaugeRenderKey.of(238, 0.0f, false)
        val neg = MonthlyUsageWidgetProvider.GaugeRenderKey.of(238, -0.0f, false)
        assertEquals(pos, neg)
        assertNotEquals(pos, MonthlyUsageWidgetProvider.GaugeRenderKey.of(238, 0.0f, true))
    }

    @Test
    fun legacyNeedsLargeMatchesBuildLegacyBreakpointIncluding210To228Dp() {
        assertTrue(MonthlyUsageWidgetProvider.legacyNeedsLarge(210, 200))
        assertTrue(MonthlyUsageWidgetProvider.legacyNeedsLarge(220, 200))
        assertTrue(MonthlyUsageWidgetProvider.legacyNeedsLarge(250, 220))
        assertFalse(MonthlyUsageWidgetProvider.legacyNeedsLarge(209, 200))
        assertFalse(MonthlyUsageWidgetProvider.legacyNeedsLarge(250, 199))
    }
}
