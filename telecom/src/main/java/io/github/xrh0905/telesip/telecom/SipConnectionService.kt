package io.github.xrh0905.telesip.telecom

import android.net.Uri
import android.telecom.CallEndpoint
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager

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
    fun hold(held: Boolean)
    fun keyPressed(key: Char?)
    fun mute(muted: Boolean)
    fun confirm(proceed: Boolean)
    fun endpoint(endpoint: CallEndpoint)
}

class SipConnection(private val controls: CallControls, incoming: Boolean, address: Uri) : Connection() {
    private var finished = false
    init {
        setAddress(address, TelecomManager.PRESENTATION_ALLOWED)
        setAudioModeIsVoip(true)
        connectionCapabilities = CAPABILITY_SUPPORT_HOLD or CAPABILITY_MUTE
        setInitializing()
        if (incoming) setRinging() else setDialing()
    }

    fun connected() {
        if (finished) return
        connectionCapabilities = CAPABILITY_SUPPORT_HOLD or CAPABILITY_HOLD or CAPABILITY_MUTE
        setActive()
    }

    fun finish(cause: Int, message: String?) {
        if (finished) return
        finished = true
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
    override fun onHold() = controls.hold(true)
    override fun onUnhold() = controls.hold(false)
    override fun onPlayDtmfTone(c: Char) = controls.keyPressed(c)
    override fun onStopDtmfTone() = controls.keyPressed(null)
    override fun onPostDialContinue(proceed: Boolean) = controls.confirm(proceed)
    override fun onMuteStateChanged(isMuted: Boolean) = controls.mute(isMuted)
    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) = controls.endpoint(callEndpoint)
}
