package app.sweepphoto.ui.common

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Chinese date headers for the dated photo index. */
object DayLabel {

    private val sameYear = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)
    private val otherYear = DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)

    fun format(dateKey: String, today: LocalDate = LocalDate.now()): String {
        val date = runCatching { LocalDate.parse(dateKey) }.getOrElse { return dateKey }
        return when {
            date == today -> "今天 · ${monthDay(date)}"
            date == today.minusDays(1) -> "昨天 · ${monthDay(date)}"
            date.year == today.year -> sameYear.format(date)
            else -> otherYear.format(date)
        }
    }

    private fun monthDay(date: LocalDate): String = "${date.monthValue}月${date.dayOfMonth}日"
}
