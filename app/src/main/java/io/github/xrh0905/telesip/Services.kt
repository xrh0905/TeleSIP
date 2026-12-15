package io.github.xrh0905.telesip

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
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

class TeleSipApp : Application(), TelecomHost {
    val controller by lazy { PhoneController(this) }
    override val telecom get() = controller.calls
}

internal fun Context.recentUserStop(store: AccountStore): Boolean = runCatching {
    val info = getSystemService(ActivityManager::class.java)
        ?.getHistoricalProcessExitReasons(packageName, 0, 1)?.firstOrNull()
    info != null && info.timestamp > store.lastAction && info.reason == ApplicationExitInfo.REASON_USER_REQUESTED
}.getOrDefault(false)

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val store = AccountStore(context)
        if (store.enabled && !context.recentUserStop(store) &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            runCatching { context.startForegroundService(Intent(context, StandbyService::class.java)) }
        }
    }
}

private const val STANDBY = 701
private const val MEDIA = 702
internal const val STANDBY_CHANNEL = "standby"
private const val STOP = "stop"
private const val RETRY = "retry"

private fun Service.notice(text: Int, actions: Boolean): Notification {
    val manager = checkNotNull(getSystemService(NotificationManager::class.java))
    manager.createNotificationChannel(NotificationChannel(STANDBY_CHANNEL, getString(R.string.runtime_channel),
        NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
    val builder = Notification.Builder(this, STANDBY_CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_call)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(getString(text))
        .setContentIntent(open)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
    if (actions) {
        for ((action, label) in listOf(RETRY to R.string.runtime_retry, STOP to R.string.runtime_stop)) {
            val intent = Intent(this, StandbyService::class.java).setAction(action)
            builder.addAction(Notification.Action.Builder(null, getString(label),
                PendingIntent.getService(this, label, intent, flags)).build())
        }
    }
    return builder.build()
}

class StandbyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller get() = (application as TeleSipApp).controller
    private var started = false
    private val wake = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Handler and SIP timers can pause across deep sleep. Recheck monotonic
            // elapsed time and system permissions as soon as the device wakes.
            if (started) controller.refresh()
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A second user action may already have disabled reception while Android
        // was starting the service. Satisfy the foreground contract even then.
        if (!started) {
            try {
                startForeground(STANDBY, notice(R.string.runtime_connecting, true),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } catch (_: RuntimeException) {
                controller.standbyChanged(false, failed = true)
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        if (intent?.action == STOP || !AccountStore(this).enabled) {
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
            }, RECEIVER_NOT_EXPORTED)
            controller.standbyChanged(true)
            scope.launch {
                controller.state.map { state ->
                    when {
                        !state.loaded -> R.string.runtime_connecting
                        state.line != LineStatus.ENABLED -> R.string.runtime_line
                        else -> when (state.registration) {
                            RegistrationState.REGISTERED -> R.string.runtime_registered
                            RegistrationState.CONNECTING -> R.string.runtime_connecting
                            RegistrationState.OFFLINE -> R.string.runtime_off
                            RegistrationState.RETRYING -> R.string.runtime_retrying
                            RegistrationState.NO_NETWORK -> R.string.runtime_network
                            else -> R.string.runtime_blocked
                        }
                    }
                }.distinctUntilChanged().collect {
                    getSystemService(NotificationManager::class.java)?.notify(STANDBY, notice(it, true))
                }
            }
        }
        if (intent?.action == RETRY) controller.retry()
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
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as TeleSipApp).controller
        try {
            val redacted = notice(R.string.runtime_media, false)
            startForeground(MEDIA, callNotice(controller.calls.details(false), redacted),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            updates?.cancel()
            updates = scope.launch {
                val manager = getSystemService(NotificationManager::class.java) ?: return@launch
                var previous: List<CallDetail>? = null
                while (controller.calls.hasMedia) {
                    if (controller.granted(Manifest.permission.POST_NOTIFICATIONS) && manager.areNotificationsEnabled() &&
                        manager.getNotificationChannel(STANDBY_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE) {
                        val info = controller.calls.details(request = true)
                        if (previous != info) {
                            runCatching { manager.notify(MEDIA, callNotice(info, redacted)) }
                            previous = info
                        }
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
