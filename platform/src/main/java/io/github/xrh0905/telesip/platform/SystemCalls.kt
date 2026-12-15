package io.github.xrh0905.telesip.platform

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog.Calls
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import io.github.xrh0905.telesip.core.historyNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class CallSource { TELESIP, SIM, OTHER }
enum class SimActivity { UNKNOWN, IDLE, RINGING, OFFHOOK }

// No generated toString on call records. Never copy the cursor or its contents to disk.
class RecentCall(
    val id: Long,
    val name: String?,
    val number: String?,
    val type: Int,
    val timeMillis: Long,
    val durationSeconds: Long,
    val line: String?,
    val source: CallSource
)
data class RecentPage(
    val calls: List<RecentCall> = emptyList(),
    val more: Boolean = false,
    val unavailable: Boolean = false
)

private fun Context.allowed(permission: String) =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

private fun String?.label() = this?.take(128)?.filterNot {
    it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
}?.trim()?.takeIf(String::isNotEmpty)

private fun identify(context: Context, component: String?, id: String?): Pair<CallSource, String?> {
    val name = component?.let(ComponentName::unflattenFromString) ?: return CallSource.OTHER to null
    if (name.packageName == context.packageName) return CallSource.TELESIP to null
    val account = id?.let { key ->
        runCatching {
            context.getSystemService(TelecomManager::class.java)?.getPhoneAccount(PhoneAccountHandle(name, key))
        }.getOrNull()
    }
    val isSim = account?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) == true ||
        name.packageName == "com.android.phone" && name.className.endsWith("TelephonyConnectionService")
    return (if (isSim) CallSource.SIM else CallSource.OTHER) to account?.label?.toString().label()
}

/** Query only the visible window, including one extra row to detect if more can be read. */
@SuppressLint("MissingPermission")
suspend fun readRecents(context: Context, limit: Int): RecentPage = withContext(Dispatchers.IO) {
    val unavailable = RecentPage(unavailable = true)
    if (!context.allowed(Manifest.permission.READ_CALL_LOG)) return@withContext unavailable
    val count = limit.coerceIn(1, Int.MAX_VALUE - 1)
    val uri = Calls.CONTENT_URI.buildUpon().appendQueryParameter(Calls.LIMIT_PARAM_KEY, (count + 1).toString()).build()
    val fields = arrayOf(Calls._ID, Calls.NUMBER_PRESENTATION, Calls.NUMBER, Calls.CACHED_NAME, Calls.TYPE,
        Calls.DATE, Calls.DURATION, Calls.PHONE_ACCOUNT_COMPONENT_NAME, Calls.PHONE_ACCOUNT_ID)
    try {
        context.contentResolver.query(uri, fields, null, null, "${Calls.DATE} DESC, ${Calls._ID} DESC")?.use { cursor ->
            val rows = mutableListOf<RecentCall>()
            val labels = mutableMapOf<Pair<String?, String?>, Pair<CallSource, String?>>()
            var hasMore = false
            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                if (rows.size == count) { hasMore = true; break }
                val visible = cursor.getInt(1) == Calls.PRESENTATION_ALLOWED
                val key = cursor.getString(7) to cursor.getString(8)
                val (source, label) = labels.getOrPut(key) { identify(context, key.first, key.second) }
                rows += RecentCall(
                    id = cursor.getLong(0),
                    number = if (visible) historyNumber(cursor.getString(2)) else null,
                    name = if (visible) cursor.getString(3).label() else null,
                    type = cursor.getInt(4),
                    timeMillis = cursor.getLong(5),
                    durationSeconds = cursor.getLong(6).coerceAtLeast(0),
                    line = label,
                    source = source
                )
            }
            if (context.allowed(Manifest.permission.READ_CALL_LOG)) RecentPage(rows, hasMore) else unavailable
        } ?: unavailable
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        // Provider unavailable, installer restriction, or access revoked during the query.
        unavailable
    }
}

/** Observes cellular calls only. No incoming number or subscription identifiers leave the monitor. */
@SuppressLint("MissingPermission")
class SimMonitor(private val context: Context, private val report: (SimActivity) -> Unit) {
    private val subscriptions = context.getSystemService(SubscriptionManager::class.java)
    private val phone = context.getSystemService(TelephonyManager::class.java)
    private val listeners = mutableMapOf<TelephonyManager, CellListener>()
    private var watching = false
    private var generation = 0
    private val changed = object : SubscriptionManager.OnSubscriptionsChangedListener() {
        override fun onSubscriptionsChanged() { if (watching) rebuild() }
    }

    private inner class CellListener(val ticket: Int) : TelephonyCallback(), TelephonyCallback.CallStateListener {
        var state = -1
        override fun onCallStateChanged(state: Int) {
            if (!watching || generation != ticket) return
            this.state = state
            publish()
        }
    }

    private fun publish() {
        val values = listeners.values.map { it.state }
        report(when {
            TelephonyManager.CALL_STATE_RINGING in values -> SimActivity.RINGING
            TelephonyManager.CALL_STATE_OFFHOOK in values -> SimActivity.OFFHOOK
            values.isNotEmpty() && values.all { it == TelephonyManager.CALL_STATE_IDLE } -> SimActivity.IDLE
            else -> SimActivity.UNKNOWN
        })
    }

    private fun clear() {
        generation++
        listeners.forEach { (manager, observer) -> runCatching { manager.unregisterTelephonyCallback(observer) } }
        listeners.clear()
    }

    private fun rebuild() {
        clear()
        val ids = runCatching { subscriptions?.activeSubscriptionInfoList?.map { it.subscriptionId } }.getOrNull()
        val managers = if (ids == null) listOfNotNull(phone) else ids.distinct().mapNotNull { id ->
            runCatching { phone?.createForSubscriptionId(id) }.getOrNull()
        }
        managers.forEach { manager ->
            val observer = CellListener(generation)
            listeners[manager] = observer
            observer.state = runCatching { manager.callStateForSubscription }.getOrDefault(-1)
            runCatching { manager.registerTelephonyCallback(context.mainExecutor, observer) }
        }
        publish()
    }

    fun visible(visible: Boolean) {
        val active = visible && context.allowed(Manifest.permission.READ_PHONE_STATE)
        if (active == watching) return
        watching = active
        if (active) {
            rebuild()
            runCatching { subscriptions?.addOnSubscriptionsChangedListener(context.mainExecutor, changed) }
        } else {
            runCatching { subscriptions?.removeOnSubscriptionsChangedListener(changed) }
            clear()
            report(SimActivity.UNKNOWN)
        }
    }
}
