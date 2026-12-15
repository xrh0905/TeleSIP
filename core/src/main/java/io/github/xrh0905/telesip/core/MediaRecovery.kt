package io.github.xrh0905.telesip.core

/**
 * Per-dialog RTP watchdog. All events, including the timer, run on the call dispatcher.
 * No ambient sound or level measurements are involved. A silent RTP packet is progress.
 */
class MediaRecovery(
    private val clock: Scheduler,
    private val sample: () -> Unit,
    private val negotiate: () -> Boolean,
    private val changed: (Boolean) -> Unit,
    private val failed: () -> Unit
) {
    private data class Flow(val sent: Long, val received: Long, val reports: Long)

    private var last: Flow? = null
    private var lastSend = 0L
    private var lastReceive = 0L
    private var lastReport: Long? = null
    private var sentOnPath = false
    private var receivedOnPath = false
    private var deadline = 0L
    private var retryAt = 0L
    private var attempts = 0
    private var awaitingResult = false
    private var online = true
    private var watching = false
    private var closed = false
    private var cancel: (() -> Unit)? = null
    var recovering = false
        private set

    /** Do not infer a failure from an intentional hold, loss of audio focus or SIM arbitration. */
    fun watch(enabled: Boolean, resumed: Boolean = false) {
        if (closed || watching == enabled) return
        watching = enabled
        cancel?.invoke()
        cancel = null
        resetPath()
        if (!enabled) return
        val now = clock.now()
        lastSend = now
        lastReceive = now
        if (recovering) {
            deadline = now + MAX_RECOVERY
            // Unhold already negotiated the new media endpoint. Give it time to send packets.
            retryAt = now + if (resumed) 2500 else SETTLE
            attempts = 0
            awaitingResult = false
        }
        schedule(if (recovering) SETTLE else POLL)
    }

    /** Called after the engine has been queued to change its signaling transport. */
    fun network(available: Boolean) {
        if (closed) return
        online = available
        begin()
        attempts = 0
        awaitingResult = false
        retryAt = clock.now() + SETTLE
        if (watching) schedule(SETTLE)
    }

    private fun begin() {
        resetPath()
        if (!recovering) {
            recovering = true
            deadline = clock.now() + MAX_RECOVERY
            attempts = 0
            retryAt = clock.now()
            changed(true)
        }
    }

    private fun resetPath() {
        last = null
        lastReport = null
        sentOnPath = false
        receivedOnPath = false
    }

    private fun schedule(delay: Long) {
        cancel?.invoke()
        val wait = if (recovering) delay.coerceAtMost((deadline - clock.now()).coerceAtLeast(0)) else delay
        cancel = clock.schedule(wait) {
            cancel = null
            tick()
        }
    }

    private fun tick() {
        val now = clock.now()
        // RTCP can traverse a different port. It buys time for sparse RTP but
        // cannot prove that the audio path works or finish a recovery on its own.
        val receiveLimit = if (lastReport?.let { now - it < STALL } == true) 2 * STALL else STALL
        if (!recovering && (now - lastSend >= STALL || now - lastReceive >= receiveLimit)) begin()
        if (recovering && now >= deadline) {
            close()
            failed()
            return
        }
        if (online) {
            if (recovering && now >= retryAt) {
                attempts++
                awaitingResult = true
                // A lost transaction callback must not delay the final timeout.
                retryAt = now + 16_500 // Native transaction timeout is 15 seconds.
                if (!negotiate()) result(-1)
            }
            sample()
        }
        schedule(if (recovering && online) 500 else POLL)
    }

    fun result(code: Int) {
        if (!recovering || !awaitingResult || closed || !online || code == 0) return
        awaitingResult = false
        // A completed SIP offer only changes the route. Require fresh media on that route.
        if (code in 200..299) resetPath()
        val backoff = when {
            code in 200..299 -> (4_000L shl (attempts - 1).coerceIn(0, 2))
            attempts == 1 -> 1500L
            attempts == 2 -> 3000L
            else -> 6000L
        }
        retryAt = clock.now() + backoff
    }

    fun flow(value: String) {
        if (!watching || closed || !online) return
        val parts = value.split(',')
        if (parts.size != 3) return
        val counts = parts.map { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: return }
        val current = Flow(counts[0], counts[1], counts[2])
        val previous = last
        last = current
        if (previous == null) return
        val now = clock.now()
        val sent = current.sent > previous.sent
        if (current.reports > previous.reports) lastReport = now
        val received = current.received > previous.received
        if (sent) {
            lastSend = now
            sentOnPath = true
        }
        if (received) {
            lastReceive = now
            receivedOnPath = true
        }
        if (recovering && !awaitingResult && sentOnPath && receivedOnPath &&
            now - minOf(lastSend, lastReceive) < 2_000) {
            recovering = false
            changed(false)
        }
    }

    fun close() {
        closed = true
        cancel?.invoke()
        cancel = null
        last = null
    }

    private companion object {
        const val POLL = 1_000L
        const val SETTLE = 350L
        const val STALL = 8_000L
        const val MAX_RECOVERY = 45_000L
    }
}
