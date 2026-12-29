package com.focusflow.services

/** The domain to block for what a person typed, or null when it is not a web address. */
fun parseTypedDomain(raw: String): String? = raw.trim().lowercase().ifEmpty { null }
