package io.github.xrh0905.telesip

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.Surface
import io.github.xrh0905.telesip.core.*
import io.github.xrh0905.telesip.engine.NativeSip
import io.github.xrh0905.telesip.engine.Signal
import io.github.xrh0905.telesip.engine.SipCommand
import io.github.xrh0905.telesip.engine.SipEvent
import io.github.xrh0905.telesip.platform.AccountStore
import io.github.xrh0905.telesip.platform.SimActivity
import io.github.xrh0905.telesip.platform.SimMonitor
import io.github.xrh0905.telesip.platform.StoredLine
import io.github.xrh0905.telesip.platform.watchNetwork
import io.github.xrh0905.telesip.telecom.PhoneLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

typealias LineStatus = io.github.xrh0905.telesip.telecom.LineStatus

data class PhoneState(
    val loaded: Boolean = false,
    val loadFailed: Boolean = false,
    val account: Account? = null,
    val line: LineStatus = LineStatus.UNAVAILABLE,
    val registration: RegistrationState = RegistrationState.OFFLINE,
    val error: String? = null,
    val standby: Boolean = false,
    val doNotDisturb: Boolean = false,
    val running: Boolean = false,
    val voicemail: VoicemailState = VoicemailState(),
    val mwiError: Int? = null,
    val calls: Int = 0,
    val reconnecting: Boolean = false,
    val sim: SimActivity = SimActivity.UNKNOWN,
    val network: Boolean = false
)

/** Single process, one main-looper writer for UI requests, Telecom callbacks and JNI events. */
class PhoneController internal constructor(internal val app: TeleSipApp) {
    private val view = MutableStateFlow(PhoneState())
    val state = view.asStateFlow()
    internal var current: PhoneState
        get() = view.value
        set(value) { view.value = value }
    private val notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages = notices.asSharedFlow()
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val handler = Handler(Looper.getMainLooper())
    private val store = AccountStore(app)
    internal var line: PhoneLine? = null
        private set
    private var saving = false
    private var microphone = granted(Manifest.permission.RECORD_AUDIO)
    private var visible = false
    private val simMonitor = SimMonitor(app) { current = current.copy(sim = it) }
    private data class PendingDial(val target: DialTarget, val video: Boolean)
    private var pending: PendingDial? = null
    private val engine by lazy { NativeSip { event -> handler.post { onEvent(event) } } }
    // Instrumentation may observe event types and packet counters, never SIP payloads or digits.
    internal var diagnostics: ((String, String, Int, String) -> Unit)? = null
    internal val calls = CallManager(this)
    private val registration = Registration(this) { engine }
    private val pendingTimeout = Runnable {
        if (pending != null) {
            cancelPending()
            show(R.string.runtime_timeout)
            reconcile()
        }
    }

    init {
        watchNetwork(app, handler, registration::network)
        load()
    }

    fun retryLoad() {
        if (current.loaded && current.loadFailed && !saving) load()
    }

    private fun load() {
        current = current.copy(loaded = false, loadFailed = false)
        scope.launch {
            val record = runCatching { store.read() }
            if (record.isFailure) {
                if (current.running) app.stopService(Intent(app, StandbyService::class.java))
                current = current.copy(loaded = true, loadFailed = true, running = false,
                    error = app.getString(R.string.runtime_save))
                return@launch
            }
            val stored = record.getOrNull()
            val requested = store.enabled
            // Only a successful, unlocked read can establish which UUID is current.
            // Reconcile before registering to recover even when stale lines fill Telecom's quota.
            if (current.calls == 0 && pending == null && !saving) {
                runCatching { PhoneLine.removeObsoleteLines(app, stored?.id ?: store.recoveryHandle) }
            }
            if (stored != null) {
                line = phoneLine(stored.id, stored.account)
                runCatching { line?.ensureRegistered() }
            }
            current = current.copy(
                loaded = true, account = stored?.account,
                line = line?.status() ?: LineStatus.UNAVAILABLE,
                standby = requested && stored != null,
                doNotDisturb = stored != null && store.doNotDisturb,
                error = when {
                    requested && !microphone -> app.getString(R.string.runtime_microphone)
                    else -> null
                }
            )
            if (current.standby && microphone && !current.running) startService()
            if (stored == null && current.running) setStandby(false)
            reconcile()
        }
    }

    internal fun show(id: Int, vararg args: Any): Boolean {
        notices.tryEmit(app.getString(id, *args))
        return false
    }

    fun monitorSim(visible: Boolean) {
        this.visible = visible
        simMonitor.visible(visible)
    }

    fun refresh() {
        simMonitor.visible(visible)
        if (!current.loaded || current.loadFailed) return
        val wasAllowed = microphone
        microphone = granted(Manifest.permission.RECORD_AUDIO)
        if (current.standby && !microphone) {
            if (current.running) app.stopService(Intent(app, StandbyService::class.java))
            current = current.copy(running = false, error = app.getString(R.string.runtime_microphone))
        } else if (current.standby && !wasAllowed) {
            current = current.copy(error = null)
            if (!current.running) startService()
        }
        current = current.copy(line = line?.status() ?: LineStatus.UNAVAILABLE)
        registration.checkExpiry()
        reconcile()
    }

    fun save(account: Account): Boolean {
        val field = account.validate()
        if (field != null) return show(R.string.runtime_invalid, field)
        return change(account)
    }

    fun delete() { change(null) }

    private fun phoneLine(id: String, account: Account?) =
        PhoneLine(app, id, account?.lineName.orEmpty(), account?.shortDescription.orEmpty(),
            app.getColor(R.color.launcher_background), account?.video ?: false)

    private fun change(account: Account?): Boolean {
        if (!current.loaded || saving) return show(R.string.runtime_overlap)
        if (current.loadFailed && account != null) return show(R.string.runtime_save)
        if (current.calls > 0 || pending != null) return show(R.string.runtime_busy)
        saving = true
        if (account == null) setStandby(false)
        val old = line ?: store.recoveryHandle?.let { phoneLine(it, current.account) }
        val id = old?.handle?.id ?: UUID.randomUUID().toString()
        val next = account?.let { phoneLine(id, it) }
        scope.launch {
            try {
                next?.register()
                store.write(account?.let { StoredLine(id, it) })
                if (account == null) runCatching { old?.unregister() }
                line = next
                current = current.copy(account = account, loadFailed = false, line = next?.status() ?: LineStatus.UNAVAILABLE,
                    doNotDisturb = account != null && current.doNotDisturb,
                    error = null, voicemail = VoicemailState(), mwiError = null)
                registration.reset()
            } catch (_: Exception) {
                if (old == null) runCatching { next?.unregister() }
                else if (next != null) runCatching { old.register() }
                current = current.copy(error = app.getString(R.string.runtime_save))
                show(R.string.runtime_save)
            } finally {
                saving = false
                reconcile()
            }
        }
        return true
    }

    fun openPhoneAccounts(activity: Activity) {
        for (action in listOf(TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS, TelecomManager.ACTION_SHOW_CALL_SETTINGS, Settings.ACTION_SETTINGS)) {
            if (runCatching { activity.startActivity(Intent(action)) }.isSuccess) return
        }
        show(R.string.runtime_system)
    }

    private fun startService() {
        try {
            app.startForegroundService(Intent(app, StandbyService::class.java))
        } catch (_: RuntimeException) {
            standbyChanged(false, failed = true)
        }
    }

    fun setDoNotDisturb(enabled: Boolean) {
        if (!current.loaded || current.account == null || saving || current.doNotDisturb == enabled) return
        if (runCatching { store.setDoNotDisturb(enabled) }.isFailure) { show(R.string.runtime_save); return }
        current = current.copy(doNotDisturb = enabled)
    }

    fun setStandby(enabled: Boolean) {
        if (enabled && (current.account == null || saving)) { show(R.string.runtime_line); return }
        microphone = granted(Manifest.permission.RECORD_AUDIO)
        if (enabled && !microphone) { show(R.string.runtime_security); return }
        if (runCatching { store.standby(enabled) }.isFailure) { show(R.string.runtime_save); return }
        current = current.copy(standby = enabled, error = null)
        if (enabled) {
            startService()
        } else {
            if (current.running) app.stopService(Intent(app, StandbyService::class.java))
            standbyChanged(false)
        }
        reconcile()
    }

    private val checkLine = object : Runnable {
        override fun run() {
            if (current.running) {
                refresh()
                handler.postDelayed(this, 60_000)
            }
        }
    }

    internal fun standbyChanged(running: Boolean, failed: Boolean = false) {
        current = current.copy(running = running,
            error = if (failed) app.getString(R.string.runtime_start) else current.error)
        handler.removeCallbacks(checkLine)
        if (running) handler.postDelayed(checkLine, 60_000)
        if (failed) show(R.string.runtime_start)
        reconcile()
    }

    fun retry() {
        refresh()
        if (!current.standby || !current.running) setStandby(true)
        else registration.retry()
    }

    /** Restore the foreground listener after an OEM stop when the user brings the UI back. */
    internal fun ensureStandby() {
        if (current.loaded && !current.loadFailed && current.standby && current.account != null &&
            granted(Manifest.permission.RECORD_AUDIO) && !current.running) startService()
    }

    internal fun granted(permission: String) =
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    internal fun safeDestination(target: DialTarget): Boolean {
        val number = if (target.isSip) android.net.Uri.decode(target.main.substringAfter(':').substringBefore('@')) else target.main
        if (!number.matches(Regex("[+0-9]+"))) return true
        val emergency = runCatching { app.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number) }
            .getOrNull() ?: (number in setOf("112", "911", "110", "119", "120"))
        return !emergency || show(R.string.runtime_emergency)
    }

    fun dial(input: String, video: Boolean = false): Boolean {
        val target = runCatching { parseDial(input) }.getOrElse { return show(R.string.runtime_dial) }
        if (!safeDestination(target)) return false
        if (saving || pending != null) return show(R.string.runtime_overlap)
        if (!granted(Manifest.permission.CALL_PHONE) || !granted(Manifest.permission.RECORD_AUDIO))
            return show(R.string.runtime_security)
        refresh()
        val account = current.account ?: return show(R.string.runtime_line)
        val wantsVideo = video && account.video
        if (wantsVideo && !granted(Manifest.permission.CAMERA)) return show(R.string.runtime_camera)
        if (current.line != LineStatus.ENABLED) return show(R.string.runtime_line)
        if (current.calls >= 2) return show(R.string.runtime_full)
        if (!current.network) return show(R.string.runtime_network)
        pending = PendingDial(target, wantsVideo)
        handler.postDelayed(pendingTimeout, 30_000)
        if (current.registration in setOf(RegistrationState.FAILED, RegistrationState.AUTH_FAILED)) registration.retry()
        reconcile()
        return true
    }

    internal fun surface(id: String, kind: Int, surface: Surface?) {
        runCatching { engine.setSurface(id, kind, surface) }
    }

    internal fun cancelPending() {
        pending = null
        handler.removeCallbacks(pendingTimeout)
    }

    internal val accepting get() = !saving && current.registration == RegistrationState.REGISTERED &&
        current.line == LineStatus.ENABLED && granted(Manifest.permission.RECORD_AUDIO)

    internal fun reconcile() {
        if (!current.loaded) return
        if (current.line != LineStatus.ENABLED || !current.network || !microphone) cancelPending()
        registration.reconcile((current.running && current.standby && microphone || pending != null || calls.needsRegistration) &&
            current.line == LineStatus.ENABLED && current.account != null)
        val target = pending
        if (target != null && accepting) {
            cancelPending()
            calls.place(target.target, target.video)
        }
    }

    internal fun send(command: SipCommand) = engine.submit(command) == 0

    private fun onEvent(event: SipEvent) {
        if (event.signal == Signal.INCOMING) registration.checkExpiry()
        diagnostics?.invoke(event.signal.wire, event.id, event.code, when (event.signal) {
            Signal.STATS, Signal.AUDIO_DEBUG, Signal.FLOW -> event.value
            else -> ""
        })
        if (event.signal == Signal.BYE_RESULT && event.code !in 200..299 && event.code != 481) {
            current = current.copy(error = app.getString(R.string.runtime_bye, event.code))
            show(R.string.runtime_bye, event.code)
        }
        if (!registration.onEvent(event)) calls.event(event)
    }
}
