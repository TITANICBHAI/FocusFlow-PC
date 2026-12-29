package com.focusflow.services

import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** A typed time as "HH:mm", or null when it cannot be understood. */
fun normalizeTaskTime(raw: String): String? = raw.trim().ifEmpty { null }

/** A typed date, or null when it cannot be understood. */
fun parseTaskDate(raw: String): LocalDate? =
    runCatching { LocalDate.parse(raw.trim(), DateTimeFormatter.ISO_LOCAL_DATE) }.getOrNull()
