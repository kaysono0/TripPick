package app.sweepphoto.ui.common

import app.sweepphoto.data.workspace.AnalysisScope
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Range label rules: a single-day scope (选择一天 / custom range with equal bounds) shows one date
 * instead of a duplicated half range like「11月15日 – 15日」; multi-day ranges keep the far→near
 * order with the short connector.
 */
class ScopeRangeTest {

    @Test
    fun singleDayShowsOneDate() {
        val scope = AnalysisScope("2026-11-15", "2026-11-15")

        assertEquals("11月15日", scopeRangePlain(scope))
        assertEquals("11月15日", scopeRangeAnnotated(scope).text)
    }

    @Test
    fun sameMonthRangeKeepsShortEnd() {
        val scope = AnalysisScope("2026-10-26", "2026-11-02")

        assertEquals("10月26日 – 11月2日", scopeRangePlain(scope))
    }

    @Test
    fun sameYearRangeKeepsTwoDates() {
        val scope = AnalysisScope("2026-09-28", "2026-10-02")

        assertEquals("9月28日 – 10月2日", scopeRangePlain(scope))
    }

    @Test
    fun crossYearRangeUsesCompactDates() {
        val scope = AnalysisScope("2025-12-20", "2026-01-05")

        assertEquals("2025.12.20 至 2026.1.5", scopeRangePlain(scope))
    }

    @Test
    fun reversedBoundsStillOrderFarToNear() {
        val scope = AnalysisScope("2026-11-02", "2026-10-26")

        assertEquals("10月26日 – 11月2日", scopeRangePlain(scope))
    }
}
