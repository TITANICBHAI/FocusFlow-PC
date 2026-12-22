package com.focusflow.enforcement

/** Puts values safely into PowerShell script text. */
internal object PowerShellText {

    /**
     * PowerShell ends a single-quoted string at any of these, not only at the ASCII apostrophe:
     * `'` and the typographic quotes U+2018, U+2019, U+201A and U+201B. All are legal in Windows
     * folder names. Doubling one keeps it as part of the text.
     */
    private val SINGLE_QUOTES = Regex("['\u2018\u2019\u201A\u201B]")

    /** [value] escaped for use inside a single-quoted PowerShell string. */
    fun escapeSingleQuoted(value: String): String = SINGLE_QUOTES.replace(value) { it.value + it.value }
}
