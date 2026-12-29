package com.focusflow.services

/** The app names a person typed into a box, one or many. */
fun parseTypedProcessNames(raw: String): List<String> =
    raw.split(",").map { it.trim() }.filter { it.isNotBlank() }
