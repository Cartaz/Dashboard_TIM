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
    fun fitsLargeSizeMatchesAospBreakpoint() {
        assertTrue(MonthlyUsageWidgetProvider.fitsLargeSize(229f, 199f))
        assertTrue(MonthlyUsageWidgetProvider.fitsLargeSize(250f, 220f))
        assertFalse(MonthlyUsageWidgetProvider.fitsLargeSize(228f, 200f))
        assertFalse(MonthlyUsageWidgetProvider.fitsLargeSize(230f, 198f))
    }
}
