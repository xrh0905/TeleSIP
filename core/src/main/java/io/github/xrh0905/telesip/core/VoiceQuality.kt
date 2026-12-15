package io.github.xrh0905.telesip.core

/** Native reports loss in basis points. Unknown and stale values must never render as zero. */
data class VoiceQuality(
    val codec: String?,
    val sampleRateHz: Int?,
    val clockRateHz: Int?,
    val receiveLoss: Int?,
    val sendLoss: Int?,
    val roundTripMs: Int?,
    val receiveJitterMs: Int?,
    val sendJitterMs: Int?
) {
    companion object {
        fun parse(snapshot: String): VoiceQuality? {
            if (snapshot.length > 128) return null
            val values = snapshot.split(',')
            if (values.size != 8) return null
            val codec = when (values.first()) {
                "opus" -> "Opus"
                "G722" -> "G.722"
                "PCMA", "PCMU" -> values.first()
                "-1" -> null
                else -> return null
            }
            fun number(index: Int, range: IntRange) = values[index].toIntOrNull()?.takeIf { it in range }
            return VoiceQuality(codec, number(1, 1..192000), number(2, 1..192000),
                number(3, 0..10000), number(4, 0..10000), number(5, 0..Int.MAX_VALUE),
                number(6, 0..Int.MAX_VALUE), number(7, 0..Int.MAX_VALUE))
        }
    }
}
