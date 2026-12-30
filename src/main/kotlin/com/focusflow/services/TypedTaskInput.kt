package com.focusflow.services

import java.time.LocalDate

private val TYPED_TIME = Regex("""(\d{1,2})(?::(\d{2}))?\s*([ap])?(?:\.?m\.?)?""")
private val TYPED_DATE = Regex("""(\d{4})([-/])(\d{1,2})\2(\d{1,2})""")

/** A typed time ("9:00", "21:05", "9pm") as "HH:mm", or null when it cannot be understood. */
fun normalizeTaskTime(raw: String): String? {
    val text = raw.trim().lowercase()
    val match = TYPED_TIME.matchEntire(text) ?: return null
    val (hourText, minuteText, half) = match.destructured
    // "9" or "9m" says nothing about morning or evening.
    if (half.isEmpty() && (minuteText.isEmpty() || text.last() == 'm')) return null
    var hour = hourText.toInt()
    val minute = if (minuteText.isEmpty()) 0 else minuteText.toInt()
    if (half.isNotEmpty()) {
        if (hour !in 1..12) return null
        hour = hour % 12 + if (half == "p") 12 else 0
    }
    if (hour > 23 || minute > 59) return null
    return "%02d:%02d".format(hour, minute)
}

/** A typed date, year first ("2026-01-05", "2026/1/5"), or null. Other orders are ambiguous. */
fun parseTaskDate(raw: String): LocalDate? {
    val match = TYPED_DATE.matchEntire(raw.trim()) ?: return null
    val (year, _, month, day) = match.destructured
    return runCatching { LocalDate.of(year.toInt(), month.toInt(), day.toInt()) }.getOrNull()
}
