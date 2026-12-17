package io.github.xrh0905.telesip.core

/** Persist only under the Android Keystore key. Never include credentials in diagnostics. */
data class Account(
    val server: String = "",
    val username: String = "",
    val authId: String = "",
    val password: String = "",
    val port: String = "",
    val transport: String = "auto",
    val proxy: String = "",
    val route: String = "",
    val nat: String = "none",
    val stunServer: String = "",
    val stunUser: String = "",
    val stunPassword: String = "",
    val encryption: String = "none",
    val codecs: String = "opus,G722,PCMA,PCMU",
    val dtmf: String = "auto",
    val voicemail: String = "",
    val mwi: Boolean = false,
    val playRemoteTones: Boolean = false,
    val mwiTarget: String = "",
    val mwiPassive: Boolean = false,
    val ignoreTlsErrors: Boolean = false,
    val displayName: String = "",
    val lineName: String = "",
    val shortDescription: String = "",
    val video: Boolean = false
) {
    override fun toString() = "Account(redacted)"

    val authority: String get() {
        val host = if (':' in server && !server.startsWith('[')) "[$server]" else server
        return host + if (port.isEmpty()) "" else ":$port"
    }

    fun validate(): String? {
        if (!isHost(server)) return "server"
        if (!username.matches(Regex("""[a-zA-Z0-9!~*'()+._-]{1,255}"""))) return "username"
        if (!displayName.isValidLabel(128)) return "displayName"
        if (!lineName.isValidLabel(40)) return "lineName"
        if (!shortDescription.isValidLabel(80)) return "shortDescription"
        if (port.isNotEmpty() && (!port.all(Char::isDigit) || port.toIntOrNull() !in 1..65535)) return "port"
        if (transport !in setOf("auto", "udp", "tcp", "tls")) return "transport"
        if (encryption !in setOf("none", "srtp", "srtp-mand", "dtls_srtp")) return "encryption"
        if (dtmf !in setOf("auto", "rtp", "info", "inband")) return "dtmf"
        if (nat !in setOf("none", "stun", "turn", "ice")) return "nat"
        val selected = codecs.split(',')
        if (selected.distinct() != selected || !selected.all { it in setOf("PCMA", "PCMU", "G722", "opus") }) return "codecs"
        for ((key, value) in values()) {
            if (value.length > 1024 || value.any(Char::isISOControl)) return key
        }
        for ((key, uri) in listOf("proxy" to proxy, "route" to route)) {
            if (uri.isEmpty()) continue
            if (!safeUri(uri) || uri.substringBefore(':') !in setOf("sip", "sips") ||
                !validEndpoint(uri.substringAfter(':').substringBefore(';').substringAfter('@'))) return key
        }
        if (stunServer.isNotEmpty() || nat in setOf("stun", "turn")) {
            val scheme = stunServer.substringBefore(':')
            val protocol = stunServer.substringAfter('?', "")
            if (scheme !in setOf("turn", "turns", "stun") ||
                nat == "stun" && scheme != "stun" ||
                nat == "ice" && scheme == "turns" ||
                nat in setOf("ice", "stun") && protocol == "transport=tcp" ||
                scheme == "turns" && protocol == "transport=udp" ||
                nat == "turn" && !scheme.startsWith("turn") ||
                !validEndpoint(stunServer.substringAfter(':').substringBefore('?')) ||
                stunServer.substringAfter('?', "") !in setOf("", "transport=udp", "transport=tcp")) return "stunServer"
            if (nat != "none" && scheme.startsWith("turn")) {
                if (stunUser.isBlank()) return "stunUser"
                if (stunPassword.isEmpty()) return "stunPassword"
            }
        }
        if (ignoreTlsErrors && transport != "tls") return "ignoreTlsErrors"
        if (mwi && mwiPassive && (transport != "tls" || ignoreTlsErrors)) return "mwiPassive"
        if (mwiTarget.isNotEmpty() && !mwiTarget.matches(Regex("""[a-zA-Z0-9!~*'()+._-]{1,255}"""))) return "mwiTarget"
        if (voicemail.isNotEmpty() && runCatching { parseDial(voicemail) }.isFailure) return "voicemail"
        return null
    }

    fun values(): Map<String, String> = mapOf(
        "server" to server, "username" to username, "authId" to authId,
        "password" to password, "port" to port, "transport" to transport,
        "proxy" to proxy, "route" to route, "nat" to nat,
        "stunServer" to stunServer, "stunUser" to stunUser, "stunPassword" to stunPassword,
        "encryption" to encryption, "codecs" to codecs, "dtmf" to dtmf,
        "voicemail" to voicemail, "mwi" to mwi.toString(), "playRemoteTones" to playRemoteTones.toString(),
        "mwiTarget" to mwiTarget, "mwiPassive" to mwiPassive.toString(),
        "ignoreTlsErrors" to ignoreTlsErrors.toString(), "displayName" to displayName, "lineName" to lineName,
        "shortDescription" to shortDescription, "video" to video.toString()
    )

    companion object {
        fun from(values: Map<String, String>): Account {
            val fields = Account().values() + values
            return with(fields) {
                Account(
                    getValue("server"), getValue("username"), getValue("authId"), getValue("password"),
                    getValue("port"), getValue("transport"), getValue("proxy"), getValue("route"),
                    getValue("nat"), getValue("stunServer"), getValue("stunUser"), getValue("stunPassword"),
                    getValue("encryption"), getValue("codecs"), getValue("dtmf"), getValue("voicemail"),
                    getValue("mwi").toBooleanStrict(), getValue("playRemoteTones").toBooleanStrict(),
                    getValue("mwiTarget"), getValue("mwiPassive").toBooleanStrict(),
                    getValue("ignoreTlsErrors").toBooleanStrict(), getValue("displayName"), getValue("lineName"),
                    getValue("shortDescription"), getValue("video").toBooleanStrict()
                )
            }
        }
    }
}
