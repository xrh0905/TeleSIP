package io.github.xrh0905.telesip.core

import java.net.Inet6Address
import java.net.InetAddress

/** Never log the full dial string. The suffix can include credentials. */
data class DialTarget(val main: String, val postDial: String, val isSip: Boolean) {
    override fun toString() = "DialTarget(isSip=$isSip, hasPostDial=${postDial.isNotEmpty()})"

    fun address(account: Account): String {
        if (isSip) return main
        val transport = when (account.transport) {
            "auto" -> ""
            else -> ";transport=" + account.transport
        }
        return "sip:" + main.replace("#", "%23") + "@" + account.authority + transport
    }
}

private val phone = Regex("""\+?[0-9*#]+""")

/** Only offer a reviewed, callable address. Some dialers store extra keys in NUMBER. */
fun historyNumber(value: String?): String? {
    val raw = value?.trim()?.takeIf { it.length in 1..1024 } ?: return null
    val uri = raw.startsWith("sip:", true) || raw.startsWith("sips:", true) || '@' in raw
    val candidate = if (uri) raw else raw.takeWhile { it !in "pPwW,;" }
    if (!uri && candidate.substringAfter(':').trim().startsWith('-')) return null
    val target = runCatching { parseDial(candidate) }.getOrNull() ?: return null
    if (target.isSip) {
        val user = target.main.substringBefore('@').substringAfter(':')
        if (';' in user || user.lowercase() in setOf("anonymous", "private", "restricted", "unknown")) return null
    }
    return target.main
}
private val hostLabel = Regex("""[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?""")

internal fun isHost(value: String): Boolean {
    if (value.isEmpty() || value.length > 253) return false
    if (':' in value) {
        val raw = value.removeSurrounding("[", "]")
        return raw.matches(Regex("[a-fA-F0-9:.]+")) &&
            runCatching { InetAddress.getByName(raw) is Inet6Address }.getOrDefault(false)
    }
    if (value.all { it == '.' || it.isDigit() }) {
        val bytes = value.split('.')
        return bytes.size == 4 && bytes.all { it.length in 1..3 && it.toIntOrNull() in 0..255 }
    }
    return value.removeSuffix(".").split('.').all(hostLabel::matches)
}

internal fun validEndpoint(endpoint: String): Boolean {
    if (endpoint.startsWith("[")) {
        if (']' !in endpoint || !isHost(endpoint.substringBefore(']') + "]")) return false
        val suffix = endpoint.substringAfter(']')
        return suffix.isEmpty() || suffix.startsWith(":") && suffix.drop(1).toIntOrNull() in 1..65535
    }
    return isHost(endpoint.substringBefore(':')) &&
        (':' !in endpoint || endpoint.substringAfter(':').toIntOrNull() in 1..65535)
}

// No URI headers, embedded passwords, escaped line breaks or bare '%' escapes.
internal fun safeUri(value: String) = value.all { it.code in 33..126 && it !in "\"<>\\?{}|" } &&
    !Regex("%(?![a-fA-F0-9]{2})|%(?:0[0-9a-f]|1[0-9a-f]|7f)", RegexOption.IGNORE_CASE).containsMatchIn(value)

fun parseDial(input: String): DialTarget {
    val raw = input.trim()
    require(raw.length in 1..1024)
    val secure = raw.startsWith("sips:", true)
    if (secure || raw.startsWith("sip:", true) || '@' in raw) {
        val body = if (secure || raw.startsWith("sip:", true)) raw.substringAfter(':') else raw
        val user = body.substringBefore('@')
        require(body.count { it == '@' } == 1 && user.isNotEmpty() && ':' !in user)
        require(safeUri(body) && validEndpoint(body.substringAfter('@').substringBefore(';')))
        val scheme = if (secure) "sips:" else "sip:"
        return DialTarget(scheme + body.replace("#", "%23"), "", true)
    }
    val text = if (raw.startsWith("tel:", true)) raw.substring(4) else raw
    val number = text.filterNot { it in " ().-\u00a0" }
    val index = number.indexOfFirst { it in "pPwW,;" }.let { if (it == -1) number.length else it }
    val main = number.take(index)
    require(phone.matches(main) && main.length <= 128)
    val suffix = number.drop(index).uppercase().replace(',', 'P').replace(';', 'W')
    require(suffix.length <= 256 && suffix.all { it in "PW0123456789*#" })
    return DialTarget(main, suffix, false)
}
