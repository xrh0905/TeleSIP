package io.github.xrh0905.telesip

import android.os.SystemClock
import io.github.xrh0905.telesip.core.RegistrationBackoff
import io.github.xrh0905.telesip.core.RegistrationState
import io.github.xrh0905.telesip.core.VoicemailState
import io.github.xrh0905.telesip.engine.SipEngine
import io.github.xrh0905.telesip.engine.SipEvent
import io.github.xrh0905.telesip.engine.SipCommand
import io.github.xrh0905.telesip.engine.Signal
import io.github.xrh0905.telesip.platform.NetworkLink
import io.github.xrh0905.telesip.platform.TrustRoots
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** libre owns successful renewals. Android owns failure backoff, lifecycle and link changes. */
internal class Registration(private val owner: PhoneController, private val engine: () -> SipEngine) {
    private enum class Phase { IDLE, PREPARING, STARTING, RUNNING, STOPPING }
    private val roots = TrustRoots(owner.app)
    private var phase = Phase.IDLE
    private var network = NetworkLink()
    private val link get() = network.description
    private var activeLink = NetworkLink()
    private var retryOnReconnect = false
    private var retryNotBefore = 0L
    private var wanted = false
    private var subscribed = false
    private var blocked = false
    private var validUntil = 0L
    private var generation = 0
    private var pushed: VoicemailState? = null
    private val backoff = RegistrationBackoff()
    private val state get() = owner.current
    private val handler get() = owner.handler
    private val timeout = Runnable { failure(408, null) }
    private val retryTask = Runnable { retry() }
    private val expiry = Runnable { checkExpiry() }

    private fun status(registration: RegistrationState, error: String? = null) {
        if (registration != RegistrationState.REGISTERED) pushed = null
        owner.current = state.copy(registration = registration, error = error,
            mwiError = if (registration == RegistrationState.REGISTERED) state.mwiError else null,
            voicemail = if (registration == RegistrationState.REGISTERED) state.voicemail else VoicemailState())
    }

    fun network(value: NetworkLink) {
        if (value == network) return
        network = value
        owner.current = state.copy(network = link.isNotEmpty())
        if (!state.loaded) return
        if (phase == Phase.RUNNING && activeLink != network) {
            activeLink = network
            val pendingRetry = handler.hasCallbacks(retryTask) || retryOnReconnect
            if (subscribed && !blocked) {
                clearTimers()
                if (link.isNotEmpty() && !pendingRetry) connecting()
            }
            owner.send(SipCommand.Network(link))
            owner.calls.networkChanged(link.isNotEmpty())
            if (subscribed && !blocked && pendingRetry) {
                retryOnReconnect = link.isEmpty()
                if (!retryOnReconnect) {
                    status(RegistrationState.RETRYING)
                    handler.postDelayed(retryTask, (retryNotBefore - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                }
            }
        }
        owner.reconcile()
    }

    private fun clearTimers() {
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(retryTask)
        handler.removeCallbacks(expiry)
        validUntil = 0
    }

    fun reset() {
        blocked = false
        backoff.reset()
        wanted = false
        stop()
        status(RegistrationState.OFFLINE)
    }

    private fun stop() {
        clearTimers()
        retryOnReconnect = false
        retryNotBefore = 0
        subscribed = false
        generation++
        when (phase) {
            Phase.RUNNING, Phase.STARTING -> {
                phase = Phase.STOPPING
                owner.send(SipCommand.Stop)
            }
            Phase.PREPARING -> phase = Phase.IDLE
            else -> Unit
        }
    }

    fun reconcile(required: Boolean) {
        val wasWanted = wanted
        wanted = required
        if (!required) {
            if (wasWanted) {
                clearTimers()
                blocked = false
                backoff.reset()
                if (subscribed && state.calls > 0) owner.send(SipCommand.Unregister)
                subscribed = false
                if (state.registration !in setOf(RegistrationState.FAILED, RegistrationState.AUTH_FAILED)) {
                    status(RegistrationState.OFFLINE, state.error)
                }
            }
            if (state.calls == 0 && phase != Phase.IDLE && phase != Phase.STOPPING) stop()
            return
        }
        if (blocked) return
        if (link.isEmpty()) {
            clearTimers()
            status(RegistrationState.NO_NETWORK)
            return
        }
        if (handler.hasCallbacks(retryTask)) return
        when (phase) {
            Phase.IDLE -> start()
            Phase.RUNNING -> if (!subscribed) retry()
            else -> Unit
        }
    }

    private fun connecting() {
        status(RegistrationState.CONNECTING)
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 35_000)
    }

    private fun start() {
        val account = state.account ?: return
        phase = Phase.PREPARING
        connecting()
        val ticket = ++generation
        owner.scope.launch {
            val ca = runCatching { withContext(Dispatchers.IO) { roots.pem } }.getOrNull()
            if (ticket != generation) return@launch
            if (!wanted || link.isEmpty()) {
                phase = Phase.IDLE
                return@launch
            }
            activeLink = network
            val fields = account.values() - setOf("voicemail", "playRemoteTones", "lineName", "shortDescription") +
                mapOf("caFile" to (ca ?: ""), "network" to link)
            val arguments = fields.map { (key, value) -> "$key=$value" }.toTypedArray()
            val started = ca != null && runCatching {
                engine().start(owner.app.noBackupFilesDir.absolutePath, arguments) == 0
            }.getOrDefault(false)
            if (started) {
                phase = Phase.STARTING
                subscribed = true
            } else {
                phase = Phase.IDLE
                blocked = true
                clearTimers()
                status(RegistrationState.FAILED, owner.app.getString(R.string.runtime_engine))
                owner.cancelPending()
                owner.show(R.string.runtime_engine)
                owner.reconcile()
            }
        }
    }

    fun retry() {
        if (!wanted || link.isEmpty()) return
        if (phase == Phase.PREPARING || phase == Phase.STARTING || phase == Phase.STOPPING) return
        val remaining = retryNotBefore - SystemClock.elapsedRealtime()
        if (remaining > 0) {
            if (!handler.hasCallbacks(retryTask)) handler.postDelayed(retryTask, remaining)
            return
        }
        retryOnReconnect = false
        blocked = false
        clearTimers()
        if (phase == Phase.RUNNING) {
            connecting()
            subscribed = true
            if (!owner.send(SipCommand.Retry)) failure(-1, null)
        } else if (phase == Phase.IDLE) start()
    }

    fun checkExpiry() {
        if (validUntil == 0L) return
        val remaining = validUntil - SystemClock.elapsedRealtime()
        if (remaining <= 0) retry() else {
            handler.removeCallbacks(expiry)
            handler.postDelayed(expiry, remaining)
        }
    }

    private fun failure(code: Int, retryAfter: Long?) {
        clearTimers()
        if (!wanted || link.isEmpty()) return
        val delay = backoff.delayMillis(code, retryAfter)
        retryNotBefore = SystemClock.elapsedRealtime() +
            (retryAfter ?: 0).coerceIn(0, Int.MAX_VALUE.toLong()) * 1000L
        blocked = delay == null
        val message = owner.app.getString(if (code > 0) R.string.runtime_sip else R.string.runtime_transport, code)
        val auth = code in setOf(401, 403, 407)
        val canRetry = delay != null && state.running && state.standby
        status(when {
            auth -> RegistrationState.AUTH_FAILED
            canRetry -> RegistrationState.RETRYING
            else -> RegistrationState.FAILED
        }, message)
        owner.cancelPending()
        if (canRetry) handler.postDelayed(retryTask, checkNotNull(delay))
        owner.reconcile()
    }

    fun onEvent(event: SipEvent): Boolean {
        when (event.signal) {
            Signal.READY -> {
                if (phase == Phase.STARTING) {
                    phase = Phase.RUNNING
                    if (activeLink != network) {
                        activeLink = network
                        owner.send(SipCommand.Network(link))
                    }
                }
            }
            Signal.STOPPED -> {
                val expected = phase == Phase.STOPPING
                phase = Phase.IDLE
                subscribed = false
                if (!expected) {
                    owner.calls.engineLost()
                    if (!blocked) failure(event.code, null)
                }
                owner.reconcile()
            }
            Signal.ERROR -> {
                if (event.id.isNotEmpty() || event.value != "start") return false
                if (phase == Phase.STARTING) {
                    blocked = true
                    clearTimers()
                    owner.cancelPending()
                    status(RegistrationState.FAILED, owner.app.getString(R.string.runtime_engine) + " (" + event.code + ")")
                    owner.show(R.string.runtime_engine)
                }
            }
            Signal.REGISTERING -> if (wanted && subscribed && link.isNotEmpty() && validUntil == 0L) connecting()
            Signal.REGISTERED -> if (wanted && subscribed && link.isNotEmpty() && phase == Phase.RUNNING) {
                // rport discovery can deregister the initial Contact before replacing it.
                if (event.code <= 0) return true
                clearTimers()
                blocked = false
                backoff.reset()
                retryOnReconnect = false
                retryNotBefore = 0
                validUntil = SystemClock.elapsedRealtime() + event.code * 1000L
                checkExpiry()
                status(RegistrationState.REGISTERED)
                owner.reconcile()
            }
            Signal.FAILED -> if (subscribed && phase != Phase.STOPPING) failure(event.code, event.value.toLongOrNull())
            Signal.MWI, Signal.MWI_PUSH -> if (state.account?.mwi == true && state.registration == RegistrationState.REGISTERED) {
                VoicemailState.parse(event.value)?.let {
                    // A newer NOTIFY can clear an older pushed count. Never resurrect stale mail.
                    pushed = it.takeIf { event.signal == Signal.MWI_PUSH }
                    owner.current = state.copy(voicemail = it, mwiError = null)
                }
            }
            Signal.MWI_CLOSED -> if (state.registration == RegistrationState.REGISTERED) {
                owner.current = state.copy(voicemail = pushed ?: VoicemailState(),
                    mwiError = event.code.takeIf { it != 0 && pushed == null })
            }
            else -> return false
        }
        return true
    }
}
