package app.sweepphoto.ui.common

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import app.sweepphoto.data.workspace.AnalysisScope
import app.sweepphoto.ui.theme.Ink2
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val shortDate = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)

/**
 * ADR-0010 visual follow-up: the range is always far → near, and the connector is a
 * secondary typographic element (small, muted) instead of a full-size em dash.
 *
 * Same-year: `10月19日 – 23日` / `10月19日 – 11月3日`
 * Cross-year: `2026.10.19 至 2031.6.3`
 */
fun scopeRangeAnnotated(
    scope: AnalysisScope,
    connectorColor: Color = Ink2
): AnnotatedString {
    val (start, end) = orderedBounds(scope)
    // 选择一天 / 起止相同：只显示一个日期，避免「11月15日 – 15日」这种半截重复。
    if (start == end) return buildAnnotatedString { append(start.format(shortDate)) }
    val connector = SpanStyle(color = connectorColor, fontSize = 14.sp)
    return buildAnnotatedString {
        when {
            start.year == end.year && start.month == end.month -> {
                append(start.format(shortDate))
                append(' ')
                withStyle(connector) { append('–') }
                append(' ')
                append("${end.dayOfMonth}日")
            }

            start.year == end.year -> {
                append(start.format(shortDate))
                append(' ')
                withStyle(connector) { append('–') }
                append(' ')
                append(end.format(shortDate))
            }

            else -> {
                append(compactDate(start))
                append("  ")
                withStyle(connector) { append('至') }
                append("  ")
                append(compactDate(end))
            }
        }
    }
}

/** Plain variant for one-line settings/sheet copy where rich spans are not needed. */
fun scopeRangePlain(scope: AnalysisScope): String {
    val (start, end) = orderedBounds(scope)
    // 单日范围只显示一个日期（选择一天 / 自定义起止相同）。
    if (start == end) return start.format(shortDate)
    return when {
        start.year == end.year && start.month == end.month ->
            "${start.format(shortDate)} – ${end.dayOfMonth}日"

        start.year == end.year ->
            "${start.format(shortDate)} – ${end.format(shortDate)}"

        else -> "${compactDate(start)} 至 ${compactDate(end)}"
    }
}

private fun orderedBounds(scope: AnalysisScope): Pair<LocalDate, LocalDate> {
    val first = runCatching { LocalDate.parse(scope.startDateKey) }.getOrElse { LocalDate.now() }
    val second = runCatching { LocalDate.parse(scope.endDateKey) }.getOrElse { LocalDate.now() }
    return if (first <= second) first to second else second to first
}

private fun compactDate(date: LocalDate): String =
    "${date.year}.${date.monthValue}.${date.dayOfMonth}"
