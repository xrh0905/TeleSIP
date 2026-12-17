package io.github.xrh0905.telesip.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import io.github.xrh0905.telesip.CALL_CHANNEL
import io.github.xrh0905.telesip.LineStatus
import io.github.xrh0905.telesip.PhoneState
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.STANDBY_CHANNEL
import io.github.xrh0905.telesip.core.Account

internal enum class Access(
    val permission: String?,
    @StringRes val label: Int,
    @StringRes val explanation: Int,
) {
    MIC(Manifest.permission.RECORD_AUDIO, R.string.microphone, R.string.mic_access),
    CAMERA(Manifest.permission.CAMERA, R.string.camera, R.string.camera_access),
    CALL(Manifest.permission.CALL_PHONE, R.string.phone, R.string.call_access),
    READ(Manifest.permission.READ_PHONE_NUMBERS, R.string.line_check, R.string.read_access),
    ALERT(Manifest.permission.POST_NOTIFICATIONS, R.string.notifications, R.string.runtime_notifications_access),
    LOCAL(
        if (Build.VERSION.SDK_INT >= 37) Manifest.permission.ACCESS_LOCAL_NETWORK else null,
        R.string.local_network,
        R.string.local_access,
    ),
    // Optional. Only a direct request for the corresponding feature may ask for these.
    HISTORY(Manifest.permission.READ_CALL_LOG, R.string.call_history, R.string.history_access),
    SIM(Manifest.permission.READ_PHONE_STATE, R.string.sim_state, R.string.sim_access);

    companion object {
        // A disabled channel cannot be restored by requesting POST_NOTIFICATIONS again.
        fun blockedChannels(context: Context): Set<String> {
            val manager = context.getSystemService(NotificationManager::class.java)
            return listOf(STANDBY_CHANNEL, CALL_CHANNEL).filterTo(mutableSetOf()) {
                manager?.getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE
            }
        }

        fun granted(context: Context): Set<Access> = entries.filterTo(mutableSetOf()) {
            it.permission != null &&
                context.checkSelfPermission(it.permission) == PackageManager.PERMISSION_GRANTED &&
                (it != ALERT || context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true)
        }
    }
}

// Keep dial strings out of intents, logs and saved instance state while permissions are requested.
internal sealed interface Request {
    class Dial(val number: String, val fromKeypad: Boolean = true, val video: Boolean = false) : Request
    data object EnableStandby : Request
    class Permission(val access: Access) : Request
}

internal fun Request.missing(state: PhoneState, granted: Set<Access>): Set<Access> {
    if (this is Request.Permission) return setOf(access) - granted
    val dial = this@missing as? Request.Dial
    val required = buildSet {
        add(Access.MIC)
        if (dial != null) {
            add(Access.CALL)
            if (dial.video) add(Access.CAMERA)
        }
        if (state.line == LineStatus.UNKNOWN) add(Access.READ)
        if (Build.VERSION.SDK_INT >= 37) {
            val destination = dial?.number?.takeIf { '@' in it }
            if (state.account?.usesLocalServer() == true || destination?.isLocalAddress() == true) {
                add(Access.LOCAL)
            }
        }
    }
    return required - granted
}

// No name lookup here. A private DNS mapping can also be enabled from Settings.
private fun Account.usesLocalServer() =
    server.isLocalAddress() || proxy.isLocalAddress() || route.isLocalAddress() ||
        (nat != "none" && stunServer.isLocalAddress())

private fun String.isLocalAddress(): Boolean {
    val endpoint = trim().lowercase().substringAfterLast('@').substringBefore(';').substringBefore('?')
        .removePrefix("sip:").removePrefix("sips:").removePrefix("stun:").removePrefix("stuns:")
        .removePrefix("turn:").removePrefix("turns:")
    val host = when {
        endpoint.startsWith('[') -> endpoint.substringAfter('[').substringBefore(']')
        endpoint.count { it == ':' } > 1 -> endpoint
        else -> endpoint.substringBefore(':')
    }.trimEnd('.')
    if (host.isEmpty()) return false
    if (':' in host) {
        val prefix = host.substringBefore(':').toIntOrNull(16) ?: return false
        return prefix in 0xfc00..0xfdff || prefix in 0xfe80..0xfebf
    }
    if ('.' !in host || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa")) {
        return host != "localhost"
    }
    val ip = host.split('.').map { it.toIntOrNull() ?: return false }
    return ip.size == 4 && (ip[0] == 10 || (ip[0] == 172 && ip[1] in 16..31) ||
        (ip[0] == 192 && ip[1] == 168) || (ip[0] == 169 && ip[1] == 254))
}
