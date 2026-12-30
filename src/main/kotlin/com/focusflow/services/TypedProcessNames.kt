package com.focusflow.services

import com.focusflow.services.allowance.normalizeManualProcessName

/**
 * The app names a person typed into a box, one or many, in the form the blocker compares against:
 * separated by commas or new lines, lower case, ending in ".exe".
 */
fun parseTypedProcessNames(raw: String): List<String> =
    raw.split(",", "\n")
        .map { normalizeManualProcessName(it, isWindows = true) }
        .filter { it.isNotEmpty() }
        .distinct()
