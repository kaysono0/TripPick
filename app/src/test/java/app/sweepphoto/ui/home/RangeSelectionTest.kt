package app.sweepphoto.ui.home

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * DESIGN §5.1: the month picker always selects the whole calendar month; only the current month
 * stops at today and future months are not offered. Regression for the old behaviour that used the
 * first/last *photo day* inside the month (e.g. April 2026 became 4月5日–4月19日).
 */
class RangeSelectionTest {

    private val today = LocalDate.of(2026, 11, 2)

    @Test
    fun historicalMonthIsTheWholeCalendarMonth() {
        val scope = calendarMonthScope("2026-04", today)

        assertEquals("2026-04-01", scope?.startDateKey)
        assertEquals("2026-04-30", scope?.endDateKey)
    }

    @Test
    fun severeMidMonthPhotoSpanStillUsesCalendarBounds() {
        // 2026-09 photos only exist on the 5th…27th; the selected range must not shrink to that.
        val scope = calendarMonthScope("2026-09", today)

        assertEquals("2026-09-01", scope?.startDateKey)
        assertEquals("2026-09-30", scope?.endDateKey)
    }

    @Test
    fun currentMonthEndsToday() {
        val scope = calendarMonthScope("2026-11", today)

        assertEquals("2026-11-01", scope?.startDateKey)
        assertEquals("2026-11-02", scope?.endDateKey)
    }

    @Test
    fun futureMonthIsRejected() {
        assertNull(calendarMonthScope("2026-12", today))
        assertNull(calendarMonthScope("2027-01", today))
    }

    @Test
    fun monthLengthFollowsTheCalendar() {
        assertEquals("2025-02-28", calendarMonthScope("2025-02", today)?.endDateKey)
        assertEquals("2024-02-29", calendarMonthScope("2024-02", today)?.endDateKey)
        assertEquals("2026-06-30", calendarMonthScope("2026-06", today)?.endDateKey)
    }

    @Test
    fun invalidMonthKeyIsIgnored() {
        assertNull(calendarMonthScope("not-a-month", today))
        assertNull(calendarMonthScope("", today))
    }
}
