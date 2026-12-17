package io.github.xrh0905.telesip

import android.Manifest
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.SystemClock
import android.telecom.CallEndpoint
import android.telecom.Connection
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.VideoProfile
import android.view.Surface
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
    internal val hasVideoTransmit get() = live.values.any { it.transmittingVideo }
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

    internal fun place(target: DialTarget, video: Boolean = false) {
        val account = state.account ?: return
        val id = UUID.randomUUID().toString()
        val destination = target.address(account)
        // Telecom supports the sip scheme. Keep SIPS transport protection in the actual INVITE.
        val address = ("sip:" + destination.substringAfter(':')).toUri()
        val display = if (target.isSip) address else Uri.fromParts("tel", target.main, null)
        val videoEnabled = account.video
        val videoState = if (video && videoEnabled) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
        val call = ManagedCall(
            id, false, address, display, destination, target.postDial,
            videoEnabled = videoEnabled, initialVideoState = videoState,
        )
        live[id] = call
        update()
        try {
            checkNotNull(owner.line).place(id, address, videoState)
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
        val restricted = (event.code and 1) != 0 || user.isBlank() || user.equals("anonymous", ignoreCase = true)
        val display = when {
            restricted -> Uri.EMPTY
            user.matches(Regex("[+]?[0-9*#]{1,64}")) -> Uri.fromParts("tel", user, null)
            '@' in identity && ':' !in identity.substringBefore('@') && identity.all { it.code in 33..126 } ->
                Uri.fromParts("sip", identity, null)
            else -> Uri.EMPTY
        }
        val name = if (restricted) null else callerLabel(event.value.substringAfter('\n', ""))
        val videoEnabled = state.account?.video == true
        val videoState = if ((event.code and 2) != 0 && videoEnabled)
            VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
        val call = ManagedCall(
            event.id, true, display, display, "", "", name, restricted,
            videoEnabled = videoEnabled, initialVideoState = videoState,
        )
        live[event.id] = call
        update()
        try {
            checkNotNull(owner.line).incoming(event.id, display.takeUnless { it == Uri.EMPTY }, videoState)
        } catch (_: RuntimeException) {
            call.end(DisconnectCause.ERROR)
        }
    }

    private fun sanitizeVideoState(raw: Int, enabled: Boolean): Int? {
        if ((raw and VideoProfile.STATE_PAUSED) != 0) return null
        if (!enabled) return VideoProfile.STATE_AUDIO_ONLY
        return raw and (VideoProfile.STATE_TX_ENABLED or VideoProfile.STATE_RX_ENABLED)
    }

    override fun create(
        handle: PhoneAccountHandle?, id: String?, incoming: Boolean, address: Uri?, videoState: Int
    ): Connection? {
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
                val account = state.account ?: return null
                val requested = sanitizeVideoState(videoState, account.video) ?: return null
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
                ManagedCall(
                    externalId, false, address, address, target.address(account), "",
                    videoEnabled = account.video, initialVideoState = requested,
                ).also { live[externalId] = it; update() }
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
        private val restricted: Boolean = false, private val videoEnabled: Boolean = false,
        initialVideoState: Int = 0
    ) : CallControls, DialOutput {
        val session = CallSession(id, incoming, PostDial(suffix, this@CallManager, this))
        var videoState: Int = (if (videoEnabled) initialVideoState else 0) and 3
            private set
        var videoDowngraded = false
            private set
        private var pendingModifyRequest: Int? = null
        private var modifyTimeout: (() -> Unit)? = null
        val transmittingVideo get() = media && !session.terminal && !videoDowngraded &&
            !session.videoDowngraded && (videoState and VideoProfile.STATE_TX_ENABLED) != 0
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

        init {
            session.setupVideo(videoState)
            limit(15_000)
        }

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
                quality.takeUnless { session.recovering }, session.recovering, srtp,
                videoState, videoDowngraded)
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
            val c = SipConnection(
                this, checkNotNull(owner.line), session.incoming, display, callerName, restricted,
                videoEnabled, session.videoState,
            )
            connection = c
            session.focus(focus)
            refreshStatus()
            limit(120_000)
            if (!session.incoming) {
                if (!startMedia() || !owner.send(SipCommand.Dial(id, destination, session.videoState != 0))) {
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

        override fun answer(requestedState: Int) {
            if (!session.answer()) return
            val requested = if ((requestedState and VideoProfile.STATE_PAUSED) != 0) {
                VideoProfile.STATE_AUDIO_ONLY
            } else {
                requestedState and (VideoProfile.STATE_TX_ENABLED or VideoProfile.STATE_RX_ENABLED)
            }
            val offeredVideo = videoEnabled && videoState != VideoProfile.STATE_AUDIO_ONLY
            var effective = if (offeredVideo) requested else VideoProfile.STATE_AUDIO_ONLY
            if ((effective and VideoProfile.STATE_TX_ENABLED) != 0 &&
                !owner.granted(Manifest.permission.CAMERA)) {
                effective = effective and VideoProfile.STATE_TX_ENABLED.inv() and 3
            }
            session.setupVideo(effective)
            this.videoState = session.videoState
            connection?.applyVideoState(this.videoState)
            refreshStatus()
            limit(30_000)
            if (!startMedia() || !owner.send(SipCommand.Answer(id, effective))) end(DisconnectCause.ERROR)
        }

        override fun videoModify(from: Int, to: Int) {
            val current = videoState
            fun fail(status: Int = Connection.VideoProvider.SESSION_MODIFY_REQUEST_FAIL) {
                connection?.notifyLocalModifyResult(status, to, current)
            }
            if (session.terminal) { fail(); return }
            if ((to and VideoProfile.STATE_PAUSED) != 0) { fail(); return }
            if (to != VideoProfile.STATE_AUDIO_ONLY && (from == VideoProfile.STATE_AUDIO_ONLY ||
                    session.videoDowngraded || videoDowngraded || current == VideoProfile.STATE_AUDIO_ONLY)) {
                fail()
                return
            }
            if (to != VideoProfile.STATE_AUDIO_ONLY && to != current) { fail(); return }
            if (to == current) {
                connection?.notifyLocalModifyResult(
                    Connection.VideoProvider.SESSION_MODIFY_REQUEST_SUCCESS, to, current)
                return
            }
            if (to != VideoProfile.STATE_AUDIO_ONLY) { fail(); return }
            if (pendingModifyRequest != null) { fail(); return }
            pendingModifyRequest = to
            if (!owner.send(SipCommand.VideoDowngrade(id))) {
                pendingModifyRequest = null
                fail()
                return
            }
            modifyTimeout?.invoke()
            modifyTimeout = schedule(35_000) {
                val pending = pendingModifyRequest ?: return@schedule
                pendingModifyRequest = null
                modifyTimeout = null
                connection?.notifyLocalModifyResult(
                    Connection.VideoProvider.SESSION_MODIFY_REQUEST_TIMED_OUT, pending, videoState)
                refreshStatus()
            }
        }

        override fun videoResponse(state: Int) {
            if (session.terminal || state != VideoProfile.STATE_AUDIO_ONLY) return
            session.remoteVideoDowngrade()
            videoState = session.videoState
            videoDowngraded = session.videoDowngraded
            connection?.applyVideoState(VideoProfile.STATE_AUDIO_ONLY)
            refreshStatus()
        }

        override fun videoSurface(kind: Int, surface: Surface?) {
            if (session.terminal) return
            owner.surface(id, kind, surface)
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
            modifyTimeout?.invoke()
            modifyTimeout = null
            pendingModifyRequest = null
            tone?.release()
            tone = null
            val c = connection
            connection = null
            c?.finish(cause, when {
                mediaTimeout -> app.getString(R.string.media_lost)
                code >= 300 -> app.getString(R.string.runtime_sip, code)
                else -> null
            })
            if (c != null && videoEnabled && sipStarted) {
                owner.surface(id, 0, null)
                owner.surface(id, 1, null)
            }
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
                Signal.VIDEO -> {
                    session.videoNegotiated(event.code)
                    videoState = session.videoState
                    connection?.applyVideoState(event.code)
                    refreshStatus()
                }
                Signal.VIDEO_DOWNGRADE -> {
                    modifyTimeout?.invoke()
                    modifyTimeout = null
                    if (event.code == 0) {
                        if (!session.localVideoDowngrade()) session.videoNegotiated(VideoProfile.STATE_AUDIO_ONLY)
                        videoState = session.videoState
                        videoDowngraded = true
                        connection?.applyVideoState(VideoProfile.STATE_AUDIO_ONLY)
                        pendingModifyRequest?.let { pending ->
                            pendingModifyRequest = null
                            connection?.notifyLocalModifyResult(
                                Connection.VideoProvider.SESSION_MODIFY_REQUEST_SUCCESS, pending,
                                VideoProfile.STATE_AUDIO_ONLY,
                            )
                        }
                    } else {
                        pendingModifyRequest?.let { pending ->
                            pendingModifyRequest = null
                            val status = when {
                                event.code == -110 -> Connection.VideoProvider.SESSION_MODIFY_REQUEST_TIMED_OUT
                                event.code in 400..599 -> Connection.VideoProvider.SESSION_MODIFY_REQUEST_REJECTED_BY_REMOTE
                                else -> Connection.VideoProvider.SESSION_MODIFY_REQUEST_FAIL
                            }
                            connection?.notifyLocalModifyResult(status, pending, videoState)
                            owner.show(R.string.runtime_video_downgrade)
                        }
                    }
                    refreshStatus()
                }
                Signal.REMOTE_VIDEO_DOWNGRADE -> {
                    session.remoteVideoDowngrade()
                    videoState = session.videoState
                    videoDowngraded = session.videoDowngraded
                    connection?.applyVideoState(VideoProfile.STATE_AUDIO_ONLY)
                    connection?.notifyRemoteModifyRequest(VideoProfile.STATE_AUDIO_ONLY)
                    modifyTimeout?.invoke()
                    modifyTimeout = null
                    pendingModifyRequest?.let { pending ->
                        pendingModifyRequest = null
                        connection?.notifyLocalModifyResult(
                            Connection.VideoProvider.SESSION_MODIFY_REQUEST_FAIL, pending, videoState)
                    }
                    refreshStatus()
                }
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
                    "flow", "quality", "stats", "video" -> Unit
                    "recover" -> recovery.result(event.code)
                    "hold" -> holdFailed()
                    "digit" -> { session.tones.cancelAuto(); owner.show(R.string.runtime_tones) }
                    "videoDown" -> {
                        modifyTimeout?.invoke()
                        modifyTimeout = null
                        pendingModifyRequest?.let { pending ->
                            pendingModifyRequest = null
                            connection?.notifyLocalModifyResult(
                                Connection.VideoProvider.SESSION_MODIFY_REQUEST_FAIL, pending, videoState)
                            owner.show(R.string.runtime_video_downgrade)
                            refreshStatus()
                        }
                    }
                    else -> end(DisconnectCause.ERROR)
                }
                else -> Unit // Registration and diagnostic events have no call controls.
            }
        }
    }
}
