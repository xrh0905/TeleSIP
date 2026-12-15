package io.github.xrh0905.telesip.telecom

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager

enum class LineStatus { UNKNOWN, DISABLED, ENABLED, UNAVAILABLE }

class PhoneLine(private val context: Context, id: String) {
    private val manager = context.getSystemService(TelecomManager::class.java)
    val handle = PhoneAccountHandle(ComponentName(context, SipConnectionService::class.java), id)

    fun register() {
        checkNotNull(manager).registerPhoneAccount(
            PhoneAccount.builder(handle, "TeleSIP")
                .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_SIP, PhoneAccount.SCHEME_TEL))
                .setShortDescription("TeleSIP")
                .build()
        )
    }

    fun unregister() { manager?.unregisterPhoneAccount(handle) }

    @SuppressLint("MissingPermission")
    fun status(): LineStatus {
        val tm = manager ?: return LineStatus.UNAVAILABLE
        return try {
            val own = if (Build.VERSION.SDK_INT >= 35) {
                runCatching { tm.registeredPhoneAccounts.singleOrNull { it.accountHandle == handle } }.getOrNull()
            } else null
            val account = own ?: tm.getPhoneAccount(handle) ?: return LineStatus.UNAVAILABLE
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

    fun incoming(id: String, address: Uri) {
        check(status() == LineStatus.ENABLED)
        checkNotNull(manager).addNewIncomingCall(handle, Bundle().apply {
            putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, address)
            putString(SESSION_ID, id)
        })
    }
}

internal const val SESSION_ID = "io.github.xrh0905.telesip.extra.SESSION_ID"
