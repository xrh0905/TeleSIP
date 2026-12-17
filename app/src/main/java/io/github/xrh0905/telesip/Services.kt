package io.github.xrh0905.telesip

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PowerManager
import io.github.xrh0905.telesip.core.RegistrationState
import io.github.xrh0905.telesip.platform.AccountStore
import io.github.xrh0905.telesip.telecom.TelecomHost
import io.github.xrh0905.telesip.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID

class TeleSipApp : Application(), TelecomHost {
    val controller by lazy { PhoneController(this) }
    override val telecom get() = controller.calls

    override fun onCreate() {
        super.onCreate()
        // Create both before Settings can link to them. Reusing the standby ID keeps existing choices.
        fun channel(id: String, name: Int) = NotificationChannel(id, getString(name),
            NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java)?.createNotificationChannels(
            listOf(channel(STANDBY_CHANNEL, R.string.runtime_channel), channel(CALL_CHANNEL, R.string.runtime_call_channel)),
        )
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val store = AccountStore(context)
        if (store.enabled &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            runCatching { context.startForegroundService(Intent(context, StandbyService::class.java)) }
        }
    }
}

private const val STANDBY = 701
private const val MEDIA = 702
internal const val STANDBY_CHANNEL = "standby"
internal const val CALL_CHANNEL = "call"
private const val RETRY = "io.github.xrh0905.telesip.RETRY"
private const val DND_ON = "io.github.xrh0905.telesip.DND_ON"
private const val DND_OFF = "io.github.xrh0905.telesip.DND_OFF"

private fun Service.notice(channel: String, text: String): Notification.Builder {
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
    return Notification.Builder(this, channel)
        .setSmallIcon(R.drawable.ic_stat_call)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(text)
        .setContentIntent(open)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
}

private data class StandbyNotice(val text: Int, val dnd: Boolean, val retry: Boolean)

private fun PhoneState.standbyNotice(): StandbyNotice {
    val text = when {
        !loaded -> R.string.runtime_connecting
        line != LineStatus.ENABLED -> R.string.runtime_line
        else -> when (registration) {
            RegistrationState.REGISTERED -> if (doNotDisturb) R.string.runtime_registered_dnd else R.string.runtime_registered
            RegistrationState.CONNECTING -> R.string.runtime_connecting
            RegistrationState.OFFLINE -> R.string.runtime_off
            RegistrationState.RETRYING -> R.string.runtime_retrying
            RegistrationState.NO_NETWORK -> R.string.runtime_network
            else -> R.string.runtime_blocked
        }
    }
    val retry = loaded && network && line == LineStatus.ENABLED && when (registration) {
        RegistrationState.OFFLINE, RegistrationState.RETRYING,
        RegistrationState.FAILED, RegistrationState.AUTH_FAILED -> true
        else -> false
    }
    return StandbyNotice(text, doNotDisturb, retry)
}

class StandbyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller get() = (application as TeleSipApp).controller
    private var started = false
    private val session = UUID.randomUUID().toString()

    private fun standbyNotification(status: StandbyNotice): Notification {
        val builder = notice(STANDBY_CHANNEL, getString(status.text))
        fun action(name: String, label: Int) {
            // Only the running service receives this broadcast. An old action cannot start it.
            val intent = Intent(name).setPackage(packageName).setIdentifier(session)
            val pending = PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(null, getString(label), pending).build())
        }
        if (status.retry) action(RETRY, R.string.runtime_retry)
        if (status.dnd) action(DND_OFF, R.string.runtime_dnd_off) else action(DND_ON, R.string.runtime_dnd_on)
        return builder.build()
    }

    private val wake = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!started) return
            // Handler and SIP timers can pause across deep sleep. Recheck monotonic
            // elapsed time and system permissions as soon as the device wakes.
            if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) {
                controller.refresh()
                return
            }
            val state = controller.current
            if (intent.identifier != session || !state.standby || !state.running || state.account == null) return
            when (intent.action) {
                RETRY -> if (state.standbyNotice().retry) controller.retry()
                DND_ON -> if (!state.doNotDisturb) controller.setDoNotDisturb(true)
                DND_OFF -> if (state.doNotDisturb) controller.setDoNotDisturb(false)
            }
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Ignore legacy service PendingIntents after an update. Only plain starts request standby.
        if (intent?.action != null) {
            if (started) return START_STICKY
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // A second user action may already have disabled reception while Android
        // was starting the service. Satisfy the foreground contract even then.
        if (!started) {
            try {
                startForeground(STANDBY, notice(STANDBY_CHANNEL, getString(R.string.runtime_connecting)).build(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } catch (_: RuntimeException) {
                controller.standbyChanged(false, failed = true)
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        if (!AccountStore(this).enabled) {
            controller.setStandby(false)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!controller.granted(Manifest.permission.RECORD_AUDIO) || controller.current.loadFailed) {
            controller.refresh()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!started) {
            started = true
            registerReceiver(wake, IntentFilter(Intent.ACTION_SCREEN_ON).apply {
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                addAction(RETRY)
                addAction(DND_ON)
                addAction(DND_OFF)
            }, RECEIVER_NOT_EXPORTED)
            controller.standbyChanged(true)
            scope.launch {
                controller.state.map { it.standbyNotice() }.distinctUntilChanged().collect {
                    val notification = standbyNotification(it)
                    runCatching { getSystemService(NotificationManager::class.java)?.notify(STANDBY, notification) }
                }
            }
        }
        return START_STICKY
    }
    override fun onDestroy() {
        scope.cancel()
        if (started) {
            unregisterReceiver(wake)
            controller.standbyChanged(false)
        }
        super.onDestroy()
    }
}

class MediaService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var updates: Job? = null

    private fun foregroundTypes(controller: PhoneController): Int =
        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
            (if (controller.granted(Manifest.permission.RECORD_AUDIO))
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
            (if (controller.granted(Manifest.permission.CAMERA) && controller.calls.hasVideoTransmit)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)

    /**
     * A background answer cannot always start a while-in-use FGS. Try the full
     * media type first, then fall back to a phone-call FGS so the call stays up.
     */
    private fun beginForeground(controller: PhoneController, notification: Notification): Int {
        val full = foregroundTypes(controller)
        val call = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val camera = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        val candidates = listOf(
            full,
            full and camera.inv(),
            call or mic,
            call,
            mic,
        ).filter { it != 0 }.distinct()
        var failure: SecurityException? = null
        for (types in candidates) {
            try {
                startForeground(MEDIA, notification, types)
                return types
            } catch (error: SecurityException) {
                failure = error
            }
        }
        throw failure ?: SecurityException("media foreground service denied")
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as TeleSipApp).controller
        try {
            val redacted = notice(CALL_CHANNEL, getString(R.string.runtime_media)).build()
            val initial = callNotice(controller.calls.details(false), redacted)
            var types = beginForeground(controller, initial)
            updates?.cancel()
            updates = scope.launch {
                val manager = getSystemService(NotificationManager::class.java)
                var previous: List<CallDetail>? = null
                while (controller.calls.hasMedia) {
                    // Telecom extras use this sample even if Android hides the foreground notification.
                    val info = controller.calls.details(request = true)
                    val nextTypes = foregroundTypes(controller)
                    if (nextTypes != types) {
                        runCatching { startForeground(MEDIA, callNotice(info, redacted), nextTypes) }
                            .onSuccess { types = nextTypes }
                    }
                    if (manager != null && controller.granted(Manifest.permission.POST_NOTIFICATIONS) &&
                        manager.areNotificationsEnabled() &&
                        manager.getNotificationChannel(CALL_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE) {
                        if (previous != info) {
                            previous = runCatching { manager.notify(MEDIA, callNotice(info, redacted)); info }.getOrNull()
                        }
                    } else {
                        previous = null
                    }
                    delay(3000)
                }
            }
            // A fast 486 response can finish a call before onStartCommand runs.
            // The service owns its stop and only stops the matching startId.
            scope.launch {
                controller.state.first { !controller.calls.hasMedia }
                if (stopSelfResult(startId)) updates?.cancel()
            }
        } catch (_: RuntimeException) {
            controller.calls.mediaDenied()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
