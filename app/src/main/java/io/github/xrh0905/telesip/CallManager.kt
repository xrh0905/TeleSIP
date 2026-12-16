package io.github.xrh0905.telesip

import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.SystemClock
import android.telecom.CallEndpoint
import android.telecom.Connection
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import androidx.core.net.toUri
import io.github.xrh0905.telesip.core.*
import io.github.xrh0905.telesip.engine.SipEvent
import io.github.xrh0905.telesip.engine.SipCommand
import io.github.xrh0905.telesip.engine.Signal
import io.github.xrh0905.telesip.telecom.*
import java.util.UUID

class CallManager internal constructor(private val owner: PhoneController) : TelecomDelegate, Scheduler {
    private val app get() = owner.app
    private val state get() = owner.current
    private val live = mutableMapOf<String, ManagedCall>()
    private var focus = false
    private val releases = mutableMapOf<String, () -> Unit>()
    internal val hasMedia get() = live.values.any { it.media && !it.session.terminal }
    internal fun details(request: Boolean): List<CallDetail> =
        live.values.filter { it.media && !it.session.terminal }.map { it.detail(request) }
    internal fun connection(id: String): SipConnection? = live[id]?.connection
    internal val needsRegistration get() = live.values.any {
        !it.session.incoming && !it.session.terminal &&
            (it.session.phase == CallPhase.REQUESTED || it.onDemand)
    }
    override fun now() = SystemClock.elapsedRealtime()

    override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
        val task = Runnable(action)
        owner.handler.postDelayed(task, delayMs)
        return { owner.handler.removeCallbacks(task) }
    }

    private fun update() {
        owner.current = state.copy(calls = live.size)
        owner.reconcile()
    }

    internal fun place(target: DialTarget) {
        val account = state.account ?: return
        val id = UUID.randomUUID().toString()
        val destination = target.address(account)
        // Telecom supports the sip scheme. Keep SIPS transport protection in the actual INVITE.
        val address = ("sip:" + destination.substringAfter(':')).toUri()
        val display = if (target.isSip) address else Uri.fromParts("tel", target.main, null)
        val call = ManagedCall(id, false, address, display, destination, target.postDial)
        live[id] = call
        update()
        try {
            checkNotNull(owner.line).place(id, address)
        } catch (_: RuntimeException) {
            call.finish(DisconnectCause.ERROR)
            owner.show(R.string.runtime_call)
        }
    }

    private fun incoming(event: SipEvent) {
        if (event.id in live) return
        if (state.doNotDisturb || !owner.accepting || live.size >= 2 || !state.running || !state.standby) {
            // Local busy only. Do not withdraw registration or cancel another fork of the call.
            owner.send(SipCommand.Reject(event.id, 486))
            return
        }
        // The native parser has already separated the From address and its optional display name.
        // For an anonymous caller do not even put a real address in Telecom's request extras.
        val remote = event.value.substringBefore('\n').substringAfter('<').substringBefore('>').take(1024)
        val identity = remote.substringAfter(':').substringBefore(';').substringBefore('?')
        val user = Uri.decode(identity.substringBefore('@'))
        val restricted = event.code != 0 || user.isBlank() || user.equals("anonymous", ignoreCase = true)
        val display = when {
            restricted -> Uri.EMPTY
            user.matches(Regex("[+]?[0-9*#]{1,64}")) -> Uri.fromParts("tel", user, null)
            '@' in identity && ':' !in identity.substringBefore('@') && identity.all { it.code in 33..126 } ->
                Uri.fromParts("sip", identity, null)
            else -> Uri.EMPTY
        }
        val name = if (restricted) null else callerLabel(event.value.substringAfter('\n', ""))
        val call = ManagedCall(event.id, true, display, display, "", "", name, restricted)
        live[event.id] = call
        update()
        try {
            checkNotNull(owner.line).incoming(event.id, display.takeUnless { it == Uri.EMPTY })
        } catch (_: RuntimeException) {
            call.end(DisconnectCause.ERROR)
        }
    }

    override fun create(handle: PhoneAccountHandle?, id: String?, incoming: Boolean, address: Uri?): Connection? {
        owner.diagnostics?.let { diagnostic ->
            val expected = live[id]?.address
            val checks = listOf(handle == owner.line?.handle, id != null, expected != null,
                expected == address, expected?.schemeSpecificPart == address?.schemeSpecificPart, owner.accepting)
            diagnostic("telecomCreate", "", checks.fold(0) { bits, ok -> bits * 2 + if (ok) 1 else 0 }, "")
        }
        if (handle == null || handle != owner.line?.handle) return null
        val call = when {
            id != null -> live[id] ?: return null
            incoming -> return null
            // A normal system-dialer call on this explicitly selected PhoneAccount.
            else -> {
                if (address == null || !owner.accepting || live.size >= 2) return null
                val candidate = when (address.scheme) {
                    "tel" -> address.schemeSpecificPart
                    "sip" -> address.toString()
                    else -> return null
                }
                val target = runCatching { parseDial(candidate) }.getOrNull() ?: return null
                if (target.postDial.isNotEmpty() || !owner.safeDestination(target)) return null
                if (live.values.any { it.session.phase == CallPhase.REQUESTED &&
                        it.address.scheme == address.scheme &&
                        it.address.schemeSpecificPart == address.schemeSpecificPart }) return null
                val externalId = UUID.randomUUID().toString()
                ManagedCall(externalId, false, address, address, target.address(state.account ?: return null), "")
                    .also { live[externalId] = it; update() }
            }
        }
        if (call.session.incoming != incoming || call.session.phase != CallPhase.REQUESTED) return null
        // Telecom can re-encode reserved characters while passing a URI across processes.
        if (!incoming && (call.address.scheme != address?.scheme ||
                call.address.schemeSpecificPart != address?.schemeSpecificPart || !owner.accepting)) {
            call.finish(DisconnectCause.ERROR)
            return null
        }
        return call.attach()
    }

    override fun failed(id: String?, incoming: Boolean) {
        val call = live[id] ?: return
        if (call.session.incoming == incoming && call.session.phase == CallPhase.REQUESTED)
            call.end(DisconnectCause.ERROR)
    }

    override fun focus(granted: Boolean, released: (() -> Unit)?) {
        owner.diagnostics?.invoke("focus", "", if (granted) 1 else 0, "")
        focus = granted
        live.values.forEach { it.focusChanged(granted) }
        val ticket = if (released == null) "" else UUID.randomUUID().toString()
        if ((live.isEmpty() && state.registration != RegistrationState.REGISTERED) ||
            !owner.send(SipCommand.Focus(granted, ticket))) {
            released?.invoke()
        } else if (released != null) {
            // Acknowledge after the SIP event thread actually released the audio devices.
            val cancel = schedule(3000) { releases.remove(ticket)?.invoke() }
            releases[ticket] = { cancel(); released() }
        }
    }

    internal fun networkChanged(available: Boolean) {
        live.values.forEach { it.networkChanged(available) }
    }

    private fun updateRecovery() {
        owner.current = state.copy(reconnecting = live.values.any {
            it.session.recovering && it.session.monitorMedia
        })
    }
    internal fun mediaDenied() {
        owner.show(R.string.runtime_microphone)
        live.values.filter { it.media }.forEach { it.end(DisconnectCause.ERROR) }
    }
    internal fun engineLost() { live.values.toList().forEach { it.finish(DisconnectCause.ERROR) } }

    internal fun event(event: SipEvent) {
        when (event.signal) {
            Signal.INCOMING -> incoming(event)
            Signal.FOCUS_RELEASED -> releases.remove(event.id)?.invoke()
            else -> live[event.id]?.event(event)
        }
    }

    private inner class ManagedCall(
        val id: String, incoming: Boolean, val address: Uri, private val display: Uri,
        private val destination: String, suffix: String, private val callerName: String? = null,
        private val restricted: Boolean = false
    ) : CallControls, DialOutput {
        val session = CallSession(id, incoming, PostDial(suffix, this@CallManager, this))
        val onDemand = !state.running
        var connection: SipConnection? = null
            private set
        private var timeout: (() -> Unit)? = null
        private var holdTimeout: (() -> Unit)? = null
        private var deflecting = false
        private var tone: ToneGenerator? = null
        private var nextDisconnect: Int? = null
        private var sipStarted = incoming
        private var muted = false
        private var quality: VoiceQuality? = null
        private var srtp = false
        private var mediaTimeout = false
        private val recovery = MediaRecovery(
            this@CallManager,
            sample = { owner.send(SipCommand.Flow(id)) },
            negotiate = { owner.send(SipCommand.Recover(id)) },
            changed = { active ->
                session.recovery(active)
                if (active) {
                    quality = null
                    srtp = false
                    silence()
                }
                else requestQuality()
                owner.diagnostics?.invoke(if (active) "reconnecting" else "reconnected", id, 0, "")
                refreshStatus()
            },
            failed = {
                mediaTimeout = true
                owner.show(R.string.media_lost)
                end(DisconnectCause.ERROR)
            }
        )
        var media = false
            private set

        init { limit(15_000) }

        fun networkChanged(available: Boolean) {
            if (session.phase == CallPhase.ACTIVE) recovery.network(available)
        }

        fun focusChanged(granted: Boolean) {
            session.focus(granted)
            if (!granted) silence()
            watchMedia()
        }

        private fun watchMedia(resumed: Boolean = false) {
            recovery.watch(session.monitorMedia, resumed)
            val metadata = session.monitorMedia || session.phase == CallPhase.EARLY_MEDIA
            if (!metadata) {
                quality = null
                srtp = false
            } else if (metadata && (quality == null || resumed)) requestQuality()
            refreshStatus()
        }

        private fun refreshStatus() {
            updateRecovery()
            val c = connection ?: return
            if (session.terminal) return
            val recovering = session.recovering && session.monitorMedia
            // PhoneAccount owns line identity. Status hints hold only a distinct short
            // state; setup and active phases clear them so the dialer falls back to the line.
            val hint = when {
                recovering -> app.getString(R.string.media_reconnecting)
                session.localHold -> app.getString(R.string.media_held)
                session.remoteHold -> app.getString(R.string.media_remote_hold)
                else -> null
            }
            val info = quality.takeIf {
                (session.monitorMedia || session.phase == CallPhase.EARLY_MEDIA) && !recovering
            }
            c.updateInfo(hint, recovering, info, info != null && srtp)
        }

        private fun requestQuality() {
            if ((session.monitorMedia || session.phase == CallPhase.EARLY_MEDIA) && !session.recovering)
                owner.send(SipCommand.Quality(id))
        }

        fun detail(request: Boolean): CallDetail {
            if (request) requestQuality()
            return CallDetail(session.phase, session.localHold, session.remoteHold,
                quality.takeUnless { session.recovering }, session.recovering, srtp)
        }

        private fun limit(ms: Long) {
            timeout?.invoke()
            timeout = schedule(ms) {
                if (session.terminal) finish(nextDisconnect ?: DisconnectCause.ERROR)
                else {
                    if (!session.incoming) owner.show(R.string.runtime_timeout)
                    end(if (session.incoming) DisconnectCause.MISSED else DisconnectCause.ERROR)
                }
            }
        }

        fun attach(): Connection? {
            if (!session.attach()) return null
            val c = SipConnection(this, checkNotNull(owner.line), session.incoming, display, callerName, restricted)
            connection = c
            session.focus(focus)
            refreshStatus()
            limit(120_000)
            if (!session.incoming) {
                if (!startMedia() || !owner.send(SipCommand.Dial(id, destination))) {
                    owner.diagnostics?.invoke("dialFailed", id, if (media) 1 else 0, "")
                    finish(DisconnectCause.ERROR)
                    return null
                }
                sipStarted = true
                owner.diagnostics?.invoke("dialSent", id, 0, "")
            }
            return c
        }

        private fun startMedia(): Boolean {
            if (session.terminal) return false
            return try {
                if (!hasMedia) app.startForegroundService(Intent(app, MediaService::class.java))
                media = true
                true
            } catch (_: RuntimeException) {
                owner.show(R.string.runtime_microphone)
                false
            }
        }

        override fun answer() {
            if (!session.answer()) return
            refreshStatus()
            limit(30_000)
            if (!startMedia() || !owner.send(SipCommand.Answer(id))) end(DisconnectCause.ERROR)
        }

        override fun end(cause: Int) {
            val reject = session.incoming && session.phase in setOf(CallPhase.REQUESTED, CallPhase.RINGING)
            if (!session.terminate()) return
            recovery.close()
            updateRecovery()
            nextDisconnect = cause
            silence()
            holdTimeout?.invoke()
            if (!sipStarted || !(if (reject) owner.send(SipCommand.Reject(id)) else owner.send(SipCommand.Hangup(id)))) {
                finish(cause)
            } else limit(5_000)
        }

        fun finish(cause: Int, code: Int = 0) {
            if (!session.close()) return
            recovery.close()
            live.remove(id)
            updateRecovery()
            timeout?.invoke()
            holdTimeout?.invoke()
            tone?.release()
            tone = null
            connection?.finish(cause, when {
                mediaTimeout -> app.getString(R.string.media_lost)
                code >= 300 -> app.getString(R.string.runtime_sip, code)
                else -> null
            })
            connection = null
            update()
        }

        private fun actionTarget(address: Uri): String? {
            val scheme = address.scheme?.lowercase()
            if (scheme != null && scheme !in setOf("tel", "sip", "sips")) {
                owner.show(R.string.runtime_dial)
                return null
            }
            val target = runCatching { parseDial(address.toString()) }.getOrNull()
            if (target == null || target.postDial.isNotEmpty()) {
                owner.show(R.string.runtime_dial)
                return null
            }
            if (!owner.safeDestination(target)) return null
            val account = state.account
            if (account == null) {
                owner.show(R.string.runtime_line)
                return null
            }
            return target.address(account)
        }

        override fun deflect(address: Uri) {
            if (deflecting || !session.incoming || session.phase != CallPhase.RINGING) return
            val target = actionTarget(address) ?: return
            deflecting = true
            nextDisconnect = DisconnectCause.REJECTED
            if (!owner.send(SipCommand.Deflect(id, target))) {
                deflecting = false
                nextDisconnect = null
                owner.show(R.string.runtime_call)
                return
            }
            limit(5_000)
        }

        override fun hold(held: Boolean) {
            session.requestHold(held)?.let(::sendHold)
        }

        private fun sendHold(held: Boolean) {
            watchMedia()
            if (held) silence()
            if (!owner.send(SipCommand.Hold(id, held))) holdFailed()
            else holdTimeout = schedule(32_000) {
                // An unconfirmed re-INVITE cannot safely be treated as an active line.
                owner.show(R.string.runtime_hold)
                end(DisconnectCause.ERROR)
            }
        }

        private fun holdFailed() {
            holdTimeout?.invoke()
            session.holdResult(null)
            watchMedia()
            owner.show(R.string.runtime_hold)
        }

        override fun mute(muted: Boolean) {
            this.muted = muted
            if (!session.terminal && sipStarted) owner.send(SipCommand.Mute(id, muted))
        }

        override fun endpoint(endpoint: CallEndpoint) {
            // Android selects the device for USAGE_VOICE_COMMUNICATION. Never force the speaker.
            silence()
        }

        override fun confirm(proceed: Boolean) = session.tones.confirm(proceed)
        override fun next(key: Char) { connection?.setNextPostDialChar(key) }
        override fun waiting(remaining: String?) {
            if (remaining == null) {
                owner.diagnostics?.invoke("postDialClear", id, 0, "")
            } else {
                connection?.setPostDialWait(remaining)
                owner.diagnostics?.invoke("postDialWait", id, 0, "")
            }
        }

        override fun keyPressed(key: Char?) {
            if (key == null) session.tones.stopManual() else session.tones.manual(key)
        }

        override fun digit(key: Char?) {
            if (!owner.send(SipCommand.Digit(id, key))) {
                owner.handler.post { session.tones.cancelAuto(); owner.show(R.string.runtime_tones) }
            }
        }

        fun silence() { tone?.stopTone() }

        private fun remoteTone(key: Char?) {
            silence()
            if (!session.canSend || state.account?.playRemoteTones != true || key == null) return
            val index = "0123456789*#ABCD".indexOf(key)
            if (index == -1) return
            runCatching {
                val player = tone ?: ToneGenerator(AudioManager.STREAM_VOICE_CALL, 50).also { tone = it }
                player.startTone(ToneGenerator.TONE_DTMF_0 + index, 2000)
            }
        }

        fun event(event: SipEvent) {
            if (session.terminal && event.signal != Signal.CLOSED) return
            when (event.signal) {
                Signal.RINGING -> {
                    connection?.setRingbackRequested(true)
                    refreshStatus()
                }
                Signal.PROGRESS -> {
                    session.progress()
                    connection?.setRingbackRequested(false)
                    requestQuality()
                    refreshStatus()
                }
                Signal.ESTABLISHED -> if (session.establish()) {
                    timeout?.invoke()
                    connection?.setRingbackRequested(false)
                    mute(muted)
                    connection?.connected()
                    watchMedia()
                    if (quality != null) requestQuality()
                    if (!state.network) recovery.network(false)
                }
                Signal.MEDIA_READY -> session.mediaReady()
                Signal.FLOW -> recovery.flow(event.value)
                Signal.RECOVERY -> recovery.result(event.code)
                Signal.HELD, Signal.RESUMED -> {
                    val held = event.signal == Signal.HELD
                    if (session.requestedHold == held) {
                        holdTimeout?.invoke()
                        val next = session.holdResult(held)
                        if (held) connection?.setOnHold() else connection?.connected()
                        watchMedia(resumed = !held)
                        next?.let(::sendHold)
                    }
                }
                Signal.REMOTE_HELD -> { session.remoteHold(true); watchMedia(); silence() }
                Signal.REMOTE_RESUMED -> { session.remoteHold(false); watchMedia() }
                Signal.DTMF -> remoteTone(event.value.firstOrNull())
                Signal.QUALITY -> if ((session.monitorMedia || session.phase == CallPhase.EARLY_MEDIA) &&
                    !session.recovering) {
                    val sample = VoiceQuality.parse(event.value)
                    val secure = event.code == 1 && sample != null
                    if (quality != sample || srtp != secure) {
                        quality = sample
                        srtp = secure
                        refreshStatus()
                    }
                }
                Signal.CLOSED -> finish(nextDisconnect ?: when {
                    session.phase == CallPhase.RINGING -> DisconnectCause.MISSED
                    event.code in setOf(486, 600) -> DisconnectCause.BUSY
                    event.code in setOf(603, 607) -> DisconnectCause.REJECTED
                    event.code < 0 || event.code >= 300 -> DisconnectCause.ERROR
                    else -> DisconnectCause.REMOTE
                }, event.code)
                Signal.ERROR -> when (event.value) {
                    "flow", "quality", "stats" -> Unit
                    "recover" -> recovery.result(event.code)
                    "hold" -> holdFailed()
                    "digit" -> { session.tones.cancelAuto(); owner.show(R.string.runtime_tones) }
                    else -> end(DisconnectCause.ERROR)
                }
                else -> Unit // Registration and diagnostic events have no call controls.
            }
        }
    }
}
