package app.sweepphoto.ui.home

import app.sweepphoto.data.workspace.AnalysisScope
import java.time.LocalDate
import java.time.YearMonth

/**
 * DESIGN §5.1 range contract for the month picker: **a historical month is the whole calendar
 * month**, the current month ends today, and future months are not offered.
 *
 * Keep this pure and separate from the Compose screen so the bounds logic is unit-tested: the first
 * implementation used the first/last *photo day* inside the month, which silently showed a
 * misleading mid-month range (e.g. 2026-09 became 9月5日–9月27日 instead of 9月1日–9月30日).
 */
internal fun calendarMonthScope(monthKey: String, today: LocalDate = LocalDate.now()): AnalysisScope? {
    val month = runCatching { YearMonth.parse(monthKey) }.getOrNull() ?: return null
    val currentMonth = YearMonth.from(today)
    if (month.isAfter(currentMonth)) return null
    val end = if (month == currentMonth) today else month.atEndOfMonth()
    return AnalysisScope(startDateKey = month.atDay(1).toString(), endDateKey = end.toString())
}
