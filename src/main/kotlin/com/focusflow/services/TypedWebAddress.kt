package com.focusflow.services

import java.net.IDN

private val DOMAIN_LABEL = Regex("[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?")

/**
 * The domain to block for what a person typed or pasted ("https://www.youtube.com/watch" is
 * "youtube.com"), or null when it is not a web address the hosts file can block.
 */
fun parseTypedDomain(raw: String): String? {
    val host = raw.trim().lowercase()
        .substringAfter("://")
        .substringBefore('/').substringBefore('?').substringBefore('#')
        .substringAfterLast('@')
        .substringBefore(':')
        .removePrefix("*.")
        .trimEnd('.')
        .removePrefix("www.")
    if (host.any { it.isWhitespace() }) return null
    val ascii = runCatching { IDN.toASCII(host) }.getOrNull() ?: return null
    val labels = ascii.split('.')
    return ascii.takeIf {
        ascii.length <= 253 && labels.size >= 2 && labels.all(DOMAIN_LABEL::matches) &&
            labels.last().any(Char::isLetter)
    }
}
