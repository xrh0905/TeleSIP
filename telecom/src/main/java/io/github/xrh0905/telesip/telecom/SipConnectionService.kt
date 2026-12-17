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
import android.telecom.VideoProfile
import android.view.Surface
import io.github.xrh0905.telesip.core.VoiceQuality

interface TelecomHost { val telecom: TelecomDelegate }

interface TelecomDelegate {
    fun create(
        handle: PhoneAccountHandle?, id: String?, incoming: Boolean, address: Uri?, videoState: Int
    ): Connection?
    fun failed(id: String?, incoming: Boolean)
    fun focus(granted: Boolean, released: (() -> Unit)? = null)
}

class SipConnectionService : ConnectionService() {
    private val delegate get() = (application as TelecomHost).telecom
    private val ConnectionRequest.session get() = extras?.getString(SESSION_ID)
        ?: extras?.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)?.getString(SESSION_ID)
        ?: extras?.getBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS)?.getString(SESSION_ID)

    private fun create(request: ConnectionRequest, incoming: Boolean) =
        delegate.create(request.accountHandle, request.session, incoming, request.address, request.videoState)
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
    fun answer(videoState: Int)
    fun videoModify(from: Int, to: Int)
    fun videoResponse(state: Int)
    fun videoSurface(kind: Int, surface: Surface?)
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
    restricted: Boolean,
    private val videoEnabled: Boolean = false,
    initialVideoState: Int = 0
) : Connection() {
    private var finished = false
    private var publishedKeys = emptySet<String>()
    private var provider: VideoProvider? = null
    private var previewSurface: Surface? = null
    private var displaySurface: Surface? = null
    private val videoCaps
        get() = if (videoEnabled)
            CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL or CAPABILITY_SUPPORTS_VT_REMOTE_BIDIRECTIONAL else 0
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
            (if (incoming) CAPABILITY_SUPPORT_DEFLECT else 0) or videoCaps
        if (videoEnabled) {
            val videoProvider = VideoProvider().also { provider = it }
            setVideoProvider(videoProvider)
            setVideoState(initialVideoState and 3)
        }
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
        connectionCapabilities = CAPABILITY_SUPPORT_HOLD or CAPABILITY_HOLD or CAPABILITY_MUTE or videoCaps
        setActive()
        reportVideoFormat()
    }

    private fun reportVideoFormat() {
        if (!videoEnabled || finished) return
        provider?.changePeerDimensions(VIDEO_WIDTH, VIDEO_HEIGHT)
        provider?.changeVideoQuality(VideoProfile.QUALITY_MEDIUM)
    }

    fun finish(cause: Int, message: String?) {
        if (finished) return
        finished = true
        runCatching { setVideoProvider(null) }
        provider = null
        updateHd(false)
        if (publishedKeys.isNotEmpty()) removeExtras(publishedKeys.toList())
        statusHints = null
        setDisconnected(DisconnectCause(cause, null, message, message))
        destroy()
    }

    fun applyVideoState(state: Int) {
        if (finished) return
        setVideoState(state and 3)
        if ((state and 3) != VideoProfile.STATE_AUDIO_ONLY) reportVideoFormat()
    }

    fun notifyLocalModifyResult(status: Int, requestState: Int, responseState: Int) {
        if (finished) return
        provider?.receiveSessionModifyResponse(
            status, VideoProfile(requestState and 3), VideoProfile(responseState and 3)
        )
    }

    fun notifyRemoteModifyRequest(state: Int) {
        if (finished) return
        provider?.receiveSessionModifyRequest(VideoProfile(state and 3))
    }

    private companion object {
        const val VIDEO_WIDTH = 640
        const val VIDEO_HEIGHT = 360
    }

    private inner class VideoProvider : Connection.VideoProvider() {
        override fun onSetCamera(cameraId: String?) {
            if (finished) return
            changeCameraCapabilities(VideoProfile.CameraCapabilities(640, 360, false, 1f))
        }

        override fun onSetPreviewSurface(surface: Surface?) {
            if (finished) return
            if (surface === previewSurface) return
            previewSurface = surface
            controls.videoSurface(1, surface)
        }

        override fun onSetDisplaySurface(surface: Surface?) {
            if (finished) return
            if (surface === displaySurface) return
            displaySurface = surface
            controls.videoSurface(0, surface)
        }

        override fun onSetDeviceOrientation(rotation: Int) {}
        override fun onSetZoom(zoom: Float) {}
        override fun onSetPauseImage(uri: Uri?) {}

        override fun onRequestCameraCapabilities() {
            if (finished) return
            changeCameraCapabilities(VideoProfile.CameraCapabilities(640, 360, false, 1f))
        }

        override fun onRequestConnectionDataUsage() {
            if (finished) return
            setCallDataUsage(0)
        }

        override fun onSendSessionModifyRequest(fromProfile: VideoProfile, toProfile: VideoProfile) {
            if (finished) return
            controls.videoModify(fromProfile.videoState, toProfile.videoState)
        }

        override fun onSendSessionModifyResponse(responseProfile: VideoProfile) {
            if (finished) return
            controls.videoResponse(responseProfile.videoState)
        }
    }

    override fun onAnswer() = controls.answer(VideoProfile.STATE_AUDIO_ONLY)
    override fun onAnswer(videoState: Int) = controls.answer(videoState and 3)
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
