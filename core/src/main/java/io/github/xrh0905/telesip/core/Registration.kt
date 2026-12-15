package io.github.xrh0905.telesip.core

import kotlin.random.Random

enum class RegistrationState { OFFLINE, CONNECTING, REGISTERED, RETRYING, AUTH_FAILED, FAILED, NO_NETWORK }

/** Back off transport failures, but don't repeatedly submit bad credentials. */
class RegistrationBackoff(private val random: Random = Random.Default) {
    private var attempt = 0
    fun reset() { attempt = 0 }

    fun delayMillis(status: Int, retryAfterSeconds: Long?): Long? {
        if (status in setOf(401, 403, 407, 404, 410, 488, 603)) return null
        val maximum = (2L shl attempt.coerceAtMost(8)).coerceAtMost(300) * 1000
        attempt = (attempt + 1).coerceAtMost(8)
        val floor = (retryAfterSeconds ?: 0).coerceIn(0, Int.MAX_VALUE.toLong()) * 1000
        return maxOf(floor, random.nextLong(maximum / 2, maximum + 1))
    }
}

data class VoicemailState(val waiting: Boolean? = null, val count: Int? = null) {
    companion object {
        private val counts = Regex("""^([0-9]+)\s*/\s*[0-9]+(?:\s*\(\s*[0-9]+\s*/\s*[0-9]+\s*\))?\s*$""")
        /** Reject contradictions. A malformed NOTIFY must not clear a valid indicator. */
        fun parse(body: String): VoicemailState? {
            if (body.length > 65536) return null
            val fields = body.lineSequence().takeWhile { it.isNotBlank() }
                .filter { ':' in it }.map { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                .groupBy({ it.first }, { it.second })
            return when (fields["messages-waiting"]?.singleOrNull()?.lowercase()) {
                "no" -> VoicemailState(false, 0)
                "yes" -> {
                    val line = fields["voice-message"]?.singleOrNull()
                    val n = line?.let { counts.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
                    VoicemailState(true, n?.takeIf { it > 0 })
                }
                else -> null
            }
        }
    }
}
