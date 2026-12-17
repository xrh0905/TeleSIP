package io.github.xrh0905.telesip.core

enum class CallPhase { REQUESTED, RINGING, DIALING, EARLY_MEDIA, ANSWERING, ACTIVE, ENDING, ENDED }

/** One writer (the Telecom dispatcher). IDs are never reused, including after cancellation. */
class CallSession(
    val id: String,
    val incoming: Boolean,
    val tones: PostDial,
    videoState: Int = 0
) {
    var phase = CallPhase.REQUESTED
        private set
    /** Android VideoProfile state bits: TX=1, RX=2, BIDIRECTIONAL=3, AUDIO_ONLY=0. */
    var videoState: Int = videoState and 3
        private set
    /** Once true, no path may return the call to video. */
    var videoDowngraded: Boolean = false
        private set
    var localHold = false
        private set
    var remoteHold = false
        private set
    var requestedHold: Boolean? = null
        private set
    private var desiredHold = false
    private var hasMedia = false
    private var hasFocus = false
    val terminal get() = phase == CallPhase.ENDING || phase == CallPhase.ENDED
    var recovering = false
        private set
    val monitorMedia get() = phase == CallPhase.ACTIVE && hasFocus &&
        !localHold && !remoteHold && requestedHold == null
    val canSend get() = monitorMedia && hasMedia && !recovering
    val canSendVideo get() = videoState and 1 != 0 && phase == CallPhase.ACTIVE &&
        hasFocus && !localHold && !remoteHold && requestedHold != true && !recovering

    /** Stores the locally requested video state before negotiation. Ignored once terminal or downgraded. */
    fun setupVideo(state: Int): Boolean {
        if (terminal || videoDowngraded) return false
        videoState = state and 3
        return true
    }

    /** Applies the negotiated answer state. Audio-only permanently locks out video. */
    fun videoNegotiated(state: Int) {
        if (terminal) return
        val next = state and 3
        if (videoDowngraded && next != 0) return
        videoState = next
        if (videoState == 0) videoDowngraded = true
    }

    /** Local user request to drop video on an active call. */
    fun localVideoDowngrade(): Boolean {
        if (phase != CallPhase.ACTIVE || videoDowngraded) return false
        videoDowngraded = true
        videoState = 0
        tones.setReady(canSend)
        return true
    }

    fun remoteVideoDowngrade() {
        if (terminal) return
        videoState = 0
        videoDowngraded = true
    }

    fun recovery(active: Boolean) {
        if (terminal) return
        recovering = active
        tones.setReady(canSend)
    }

    private fun move(to: CallPhase): Boolean {
        phase = to
        if (terminal) tones.end() else tones.setReady(canSend)
        return true
    }

    fun attach() = phase == CallPhase.REQUESTED && move(if (incoming) CallPhase.RINGING else CallPhase.DIALING)
    fun answer() = phase == CallPhase.RINGING && move(CallPhase.ANSWERING)
    fun progress() = phase == CallPhase.DIALING && move(CallPhase.EARLY_MEDIA)
    fun establish() = phase in setOf(CallPhase.ANSWERING, CallPhase.DIALING, CallPhase.EARLY_MEDIA) && move(CallPhase.ACTIVE)
    fun terminate() = !terminal && move(CallPhase.ENDING)
    fun close() = phase != CallPhase.ENDED && move(CallPhase.ENDED)

    fun focus(granted: Boolean) {
        hasFocus = granted
        if (!granted) hasMedia = false
        tones.setReady(canSend)
    }

    fun mediaReady() {
        if (terminal || !hasFocus || localHold || remoteHold || requestedHold == true) return
        hasMedia = true
        tones.setReady(canSend)
    }

    fun remoteHold(held: Boolean) {
        if (terminal) return
        remoteHold = held
        if (held) hasMedia = false
        tones.setReady(canSend)
    }

    /** Return the next explicit re-INVITE command, or null if none should be sent. */
    fun requestHold(held: Boolean): Boolean? {
        if (phase != CallPhase.ACTIVE) return null
        desiredHold = held
        if (requestedHold != null || held == localHold) return null
        requestedHold = held
        if (held) hasMedia = false
        tones.setReady(canSend)
        return held
    }

    fun holdResult(held: Boolean?): Boolean? {
        if (phase != CallPhase.ACTIVE || requestedHold == null) return null
        if (held != null && held != requestedHold) return null
        requestedHold = null
        if (held != null) localHold = held else desiredHold = localHold
        val next = requestHold(desiredHold)
        tones.setReady(canSend)
        return next
    }
}
