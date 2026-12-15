package io.github.xrh0905.telesip.platform

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.xrh0905.telesip.core.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class StoredLine(val id: String, val account: Account)

private val Context.store by preferencesDataStore(name = "line")
private val key = stringPreferencesKey("encrypted_v1")
private const val ALIAS = "telesip.line.v1"

/** Encrypt the whole profile, including proxy, voicemail and TURN fields, with a fresh IV on every edit. */
class AccountStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("standby", Context.MODE_PRIVATE)
    val enabled get() = prefs.getBoolean("requested", false)
    val doNotDisturb get() = prefs.getBoolean("doNotDisturb", false)

    fun setDoNotDisturb(enabled: Boolean) {
        check(prefs.edit().putBoolean("doNotDisturb", enabled).commit())
    }
    val lastAction get() = prefs.getLong("changed", 0L)
    // The random handle is already public to Telecom. Keep a recovery copy so a user
    // can remove the managed line even if Android has invalidated the profile key.
    val recoveryHandle get() = prefs.getString("handle", null)
    fun standby(value: Boolean) {
        check(prefs.edit().putBoolean("requested", value).putLong("changed", System.currentTimeMillis()).commit())
    }

    private fun secret(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }

    suspend fun read(): StoredLine? = withContext(Dispatchers.IO) {
        val data = context.store.data.first()[key] ?: return@withContext null
        val bytes = Base64.decode(data, Base64.NO_WRAP)
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(false), GCMParameterSpec(128, bytes, 0, 12))
        val obj = JSONObject(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
        val id = UUID.fromString(obj.getString("id")).toString()
        val account = Account.from(obj.keys().asSequence().associateWith { obj.getString(it) })
        check(account.validate() == null)
        if (recoveryHandle != id) prefs.edit().putString("handle", id).apply()
        StoredLine(id, account)
    }

    suspend fun write(line: StoredLine?) = withContext(Dispatchers.IO) {
        if (line == null) {
            context.store.edit { it.remove(key) }
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(ALIAS) }
            prefs.edit().remove("handle").remove("doNotDisturb").apply()
        } else {
            val plain = JSONObject(line.account.values()).put("id", line.id).toString().encodeToByteArray()
            val payload = try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, secret(true))
                cipher.iv + cipher.doFinal(plain)
            } finally {
                plain.fill(0)
            }
            context.store.edit { it[key] = Base64.encodeToString(payload, Base64.NO_WRAP) }
            prefs.edit().putString("handle", line.id).apply()
        }
        Unit
    }
}
