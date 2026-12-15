package io.github.xrh0905.telesip.telecom

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.UserManager
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import java.util.UUID

enum class LineStatus { UNKNOWN, DISABLED, ENABLED, UNAVAILABLE }

class PhoneLine(context: Context, id: String, alias: String, description: String, private val color: Int) {
    private val manager = context.getSystemService(TelecomManager::class.java)
    val handle = PhoneAccountHandle(ComponentName(context, SipConnectionService::class.java), id)
    val label = if (alias.isBlank()) "TeleSIP" else "TeleSIP · $alias"
    val shortDescription = description.ifBlank { alias.ifBlank { label } }
    val icon: Icon = Icon.createWithResource(context, context.applicationInfo.icon)

    fun register() {
        checkNotNull(manager).registerPhoneAccount(
            PhoneAccount.builder(handle, label)
                .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_SIP, PhoneAccount.SCHEME_TEL))
                .setShortDescription(shortDescription)
                .setIcon(icon)
                .setHighlightColor(color)
                .build()
        )
    }

    fun unregister() { manager?.unregisterPhoneAccount(handle) }

    companion object {
        /** Telecom can retain our old registrations after Android clears the app's data. */
        fun removeObsoleteLines(context: Context, keepId: String?) {
            if (Build.VERSION.SDK_INT < 35) return
            if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
            val tm = context.getSystemService(TelecomManager::class.java) ?: return
            val component = ComponentName(context, SipConnectionService::class.java)
            val user = Process.myUserHandle()
            val own = tm.registeredPhoneAccounts
            for (account in own) {
                val handle = account.accountHandle ?: continue
                if (handle.componentName != component || handle.userHandle != user || handle.id == keepId) continue
                // Only the managed, single-line format that TeleSIP has issued.
                if (account.capabilities != PhoneAccount.CAPABILITY_CALL_PROVIDER ||
                    account.supportedUriSchemes.size != 2 ||
                    !account.supportsUriScheme(PhoneAccount.SCHEME_SIP) ||
                    !account.supportsUriScheme(PhoneAccount.SCHEME_TEL)) continue
                val id = runCatching { UUID.fromString(handle.id) }.getOrNull() ?: continue
                if (id.version() != 4 || id.variant() != 2 || id.toString() != handle.id) continue
                // Best effort per handle. A Telecom failure must not block the current line.
                runCatching { tm.unregisterPhoneAccount(handle) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registered(): PhoneAccount? {
        val tm = manager ?: return null
        val own = if (Build.VERSION.SDK_INT >= 35) {
            runCatching { tm.registeredPhoneAccounts.singleOrNull { it.accountHandle == handle } }.getOrNull()
        } else null
        return own ?: tm.getPhoneAccount(handle)
    }

    /** In-place metadata migration, including the icon resource after a package update. */
    fun ensureRegistered() {
        val existing = registered()
        val oldIcon = existing?.icon
        if (existing == null || existing.label.toString() != label ||
            existing.shortDescription?.toString() != shortDescription || existing.highlightColor != color ||
            oldIcon?.type != Icon.TYPE_RESOURCE || oldIcon.resId != icon.resId ||
            oldIcon.resPackage != icon.resPackage) register()
    }

    @SuppressLint("MissingPermission")
    fun status(): LineStatus {
        return try {
            val account = registered() ?: return LineStatus.UNAVAILABLE
            if (account.isEnabled) LineStatus.ENABLED else LineStatus.DISABLED
        } catch (_: SecurityException) {
            LineStatus.UNKNOWN
        } catch (_: RuntimeException) {
            LineStatus.UNAVAILABLE
        }
    }

    @SuppressLint("MissingPermission")
    fun place(id: String, address: Uri) {
        check(address.scheme == "sip" && status() == LineStatus.ENABLED)
        checkNotNull(manager).placeCall(address, Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, Bundle().apply { putString(SESSION_ID, id) })
        })
    }

    fun incoming(id: String, address: Uri?) {
        check(status() == LineStatus.ENABLED)
        checkNotNull(manager).addNewIncomingCall(handle, Bundle().apply {
            if (address != null) putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, address)
            putString(SESSION_ID, id)
        })
    }
}

internal const val SESSION_ID = "io.github.xrh0905.telesip.extra.SESSION_ID"
