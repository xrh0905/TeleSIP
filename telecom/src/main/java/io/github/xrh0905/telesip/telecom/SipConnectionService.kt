package io.github.xrh0905.telesip.telecom

import android.net.Uri
import android.os.Bundle
import android.telecom.CallEndpoint
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.StatusHints
import android.telecom.TelecomManager
import io.github.xrh0905.telesip.core.VoiceQuality

interface TelecomHost { val telecom: TelecomDelegate }

interface TelecomDelegate {
    fun create(handle: PhoneAccountHandle?, id: String?, incoming: Boolean, address: Uri?): Connection?
    fun failed(id: String?, incoming: Boolean)
    fun focus(granted: Boolean, released: (() -> Unit)? = null)
}

class SipConnectionService : ConnectionService() {
    private val delegate get() = (application as TelecomHost).telecom
    private val ConnectionRequest.session get() = extras?.getString(SESSION_ID)
        ?: extras?.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)?.getString(SESSION_ID)
        ?: extras?.getBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS)?.getString(SESSION_ID)

    private fun create(request: ConnectionRequest, incoming: Boolean) =
        delegate.create(request.accountHandle, request.session, incoming, request.address)
            ?: Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR))

    override fun onCreateIncomingConnection(h: PhoneAccountHandle?, r: ConnectionRequest) = create(r, true)
    override fun onCreateOutgoingConnection(h: PhoneAccountHandle?, r: ConnectionRequest) = create(r, false)
    override fun onCreateIncomingConnectionFailed(h: PhoneAccountHandle?, r: ConnectionRequest) =
        delegate.failed(r.session, true)
    override fun onCreateOutgoingConnectionFailed(h: PhoneAccountHandle?, r: ConnectionRequest) =
        delegate.failed(r.session, false)
    override fun onConnectionServiceFocusGained() { delegate.focus(true) }
    override fun onConnectionServiceFocusLost() {
        delegate.focus(false) { connectionServiceFocusReleased() }
    }
}

interface CallControls {
    fun answer()
    fun end(cause: Int)
    fun deflect(address: Uri)
    fun hold(held: Boolean)
    fun keyPressed(key: Char?)
    fun mute(muted: Boolean)
    fun confirm(proceed: Boolean)
    fun endpoint(endpoint: CallEndpoint)
}

class SipConnection(
    private val controls: CallControls,
    private val line: PhoneLine,
    incoming: Boolean,
    address: Uri,
    callerName: String?,
    restricted: Boolean
) : Connection() {
    private var finished = false
    private var publishedKeys = emptySet<String>()
    init {
        if (incoming && restricted) {
            setAddress(null, TelecomManager.PRESENTATION_RESTRICTED)
            setCallerDisplayName(null, TelecomManager.PRESENTATION_RESTRICTED)
        } else {
            setAddress(address, TelecomManager.PRESENTATION_ALLOWED)
            if (incoming && callerName != null)
                setCallerDisplayName(callerName, TelecomManager.PRESENTATION_ALLOWED)
        }
        setAudioModeIsVoip(true)
        connectionCapabilities = CAPABILITY_SUPPORT_HOLD or CAPABILITY_MUTE or
            (if (incoming) CAPABILITY_SUPPORT_DEFLECT else 0)
        setInitializing()
        if (incoming) setRinging() else setDialing()
    }

    /** Never replace extras supplied by Telecom or another InCallService. */
    fun updateInfo(label: String?, recovering: Boolean, quality: VoiceQuality?, srtp: Boolean) {
        if (finished) return
        // Null clears the hint so system UI falls back to the PhoneAccount line identity.
        if (statusHints?.label?.toString() != label)
            statusHints = label?.let { StatusHints(it, null, null) }
        val current = quality.takeIf { !recovering }
        updateHd(current?.highDefinition == true)
        val fields = Bundle().apply {
            putString(CallExtras.LINE, line.label)
            putBoolean(CallExtras.RECONNECTING, recovering)
            if (current != null) {
                if (srtp) putBoolean(CallExtras.SRTP, true)
                addQuality(current, metrics = state == STATE_ACTIVE)
            }
        }
        val keys = fields.keySet().toSet()
        val stale = publishedKeys - keys
        if (stale.isNotEmpty()) removeExtras(stale.toList())
        putExtras(fields)
        publishedKeys = keys
    }

    private fun updateHd(enabled: Boolean) {
        val before = connectionProperties
        val after = if (enabled) before or PROPERTY_HIGH_DEF_AUDIO else before and PROPERTY_HIGH_DEF_AUDIO.inv()
        if (before != after) connectionProperties = after
    }

    fun connected() {
        if (finished) return
        connectionCapabilities = CAPABILITY_SUPPORT_HOLD or CAPABILITY_HOLD or CAPABILITY_MUTE
        setActive()
    }

    fun finish(cause: Int, message: String?) {
        if (finished) return
        finished = true
        updateHd(false)
        if (publishedKeys.isNotEmpty()) removeExtras(publishedKeys.toList())
        statusHints = null
        setDisconnected(DisconnectCause(cause, null, message, message))
        destroy()
    }

    override fun onAnswer() = controls.answer()
    override fun onAnswer(videoState: Int) = onAnswer()
    override fun onReject() = controls.end(DisconnectCause.REJECTED)
    override fun onReject(rejectReason: Int) = onReject()
    override fun onReject(replyMessage: String?) = onReject()
    override fun onAbort() = controls.end(DisconnectCause.CANCELED)
    override fun onDisconnect() = controls.end(DisconnectCause.LOCAL)
    override fun onDeflect(address: Uri) = controls.deflect(address)
    override fun onHold() = controls.hold(true)
    override fun onUnhold() = controls.hold(false)
    override fun onPlayDtmfTone(c: Char) = controls.keyPressed(c)
    override fun onStopDtmfTone() = controls.keyPressed(null)
    override fun onPostDialContinue(proceed: Boolean) = controls.confirm(proceed)
    override fun onMuteStateChanged(isMuted: Boolean) = controls.mute(isMuted)
    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) = controls.endpoint(callEndpoint)
}

/** Per-call telemetry only. Never include URIs, SIP headers, credentials or keypad input. */
object CallExtras {
    private const val PREFIX = "io.github.xrh0905.telesip.extra."
    const val LINE = PREFIX + "LINE"
    const val CODEC = PREFIX + "CODEC"
    const val SAMPLE_RATE_HZ = PREFIX + "SAMPLE_RATE_HZ"
    const val RECONNECTING = PREFIX + "RECONNECTING"
    const val SRTP = PREFIX + "SRTP"
    const val RTT_MS = PREFIX + "RTT_MS"
    const val RX_LOSS_BP = PREFIX + "RX_LOSS_BP"
    const val TX_LOSS_BP = PREFIX + "TX_LOSS_BP"
    const val RX_JITTER_MS = PREFIX + "RX_JITTER_MS"
    const val TX_JITTER_MS = PREFIX + "TX_JITTER_MS"
}

private fun Bundle.addQuality(q: VoiceQuality, metrics: Boolean) {
    q.codec?.let { putString(CallExtras.CODEC, it) }
    // Android has no Opus enum. A sample/clock rate is not the codec bandwidth.
    val codec = when (q.codec) {
        "PCMU" -> Connection.AUDIO_CODEC_G711U
        "PCMA" -> Connection.AUDIO_CODEC_G711A
        "G.722" -> Connection.AUDIO_CODEC_G722
        else -> null
    }
    if (codec != null) putInt(Connection.EXTRA_AUDIO_CODEC, codec)
    q.bitrateBps?.let { putFloat(Connection.EXTRA_AUDIO_CODEC_BITRATE_KBPS, it / 1000f) }
    q.bandwidthKhz?.let { putFloat(Connection.EXTRA_AUDIO_CODEC_BANDWIDTH_KHZ, it.toFloat()) }
    q.sampleRateHz?.let { putInt(CallExtras.SAMPLE_RATE_HZ, it) }
    if (metrics) {
        q.roundTripMs?.let { putInt(CallExtras.RTT_MS, it) }
        q.receiveLoss?.let { putInt(CallExtras.RX_LOSS_BP, it) }
        q.sendLoss?.let { putInt(CallExtras.TX_LOSS_BP, it) }
        q.receiveJitterMs?.let { putInt(CallExtras.RX_JITTER_MS, it) }
        q.sendJitterMs?.let { putInt(CallExtras.TX_JITTER_MS, it) }
    }
}
