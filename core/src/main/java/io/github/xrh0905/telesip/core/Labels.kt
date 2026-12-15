package io.github.xrh0905.telesip.core

// These strings can appear alongside a number in a system app. Block line breaks,
// Unicode bidi overrides, directional marks and invisible separators.
private fun unsafeLabelChar(c: Char) = c.isISOControl() || c == '\u061c' || c == '\u200b' ||
    c == '\u200e' || c == '\u200f' || c in '\u2028'..'\u202e' || c in '\u2066'..'\u2069' ||
    c == '\ufeff' || c == '\ufffd'

internal fun String.isValidLabel(limit: Int): Boolean =
    length <= 2 * limit && codePointCount(0, length) <= limit &&
        none(::unsafeLabelChar) && encodeToByteArray().decodeToString() == this

/** An unverified From name. The phone number is always supplied separately. */
fun callerLabel(name: String): String? {
    val clean = name.take(512).map { c -> if (unsafeLabelChar(c) || c.isWhitespace()) ' ' else c }
        .joinToString("").trim().replace(Regex(" +"), " ")
    if (clean.isEmpty()) return null
    val result = clean.substring(0, clean.offsetByCodePoints(0, minOf(80, clean.codePointCount(0, clean.length)))).trimEnd()
    return result.takeIf { it.isValidLabel(80) }
}
