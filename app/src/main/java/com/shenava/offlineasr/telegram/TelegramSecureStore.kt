package com.shenava.offlineasr.telegram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class TelegramCredentials(val apiId: Int, val apiHash: String)

/**
 * Android Keystore backed storage for Telegram api_id/api_hash and the TDLib database key.
 * Values in SharedPreferences are AES-GCM ciphertext only; plaintext secrets are never logged.
 */
class TelegramSecureStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun credentials(): TelegramCredentials? {
        val id = decryptString(prefs.getString(KEY_API_ID, null) ?: return null) ?: return null
        val hash = decryptString(prefs.getString(KEY_API_HASH, null) ?: return null) ?: return null
        val apiId = id.toIntOrNull()?.takeIf { it > 0 } ?: return null
        if (hash.isBlank()) return null
        return TelegramCredentials(apiId, hash)
    }

    fun apiIdForDisplay(): Int? {
        val stored = prefs.getString(KEY_API_ID, null) ?: return null
        return decryptString(stored)?.toIntOrNull()?.takeIf { it > 0 }
    }

    fun saveCredentials(apiId: Int, apiHash: String) {
        require(apiId > 0 && apiHash.isNotBlank())
        prefs.edit()
            .putString(KEY_API_ID, encryptString(apiId.toString()))
            .putString(KEY_API_HASH, encryptString(apiHash))
            .commit()
    }

    /** Returns the persisted 32-byte TDLib database key, creating it once if absent. */
    fun databaseKey(): ByteArray {
        val stored = prefs.getString(KEY_DB_KEY, null)
        if (stored != null) {
            val decoded = decryptBytes(stored) ?: throw IllegalStateException("کلید رمزنگاری پایگاه داده تلگرام قابل خواندن نیست.")
            if (decoded.size == 32) return decoded
            throw IllegalStateException("کلید رمزنگاری پایگاه داده تلگرام نامعتبر است.")
        }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString(KEY_DB_KEY, encryptBytes(key)).commit()
        return key
    }

    fun clearAll() {
        prefs.edit().clear().commit()
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        }
    }

    private fun encryptString(plain: String): String = encryptBytes(plain.toByteArray(Charsets.UTF_8))

    private fun decryptString(encoded: String): String? =
        decryptBytes(encoded)?.toString(Charsets.UTF_8)

    private fun encryptBytes(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain)
        return "v1." + Base64.encodeToString(iv, Base64.NO_WRAP) + "." +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    private fun decryptBytes(encoded: String): ByteArray? = runCatching {
        val parts = encoded.split('.')
        if (parts.size != 3 || parts[0] != "v1") return null
        val iv = Base64.decode(parts[1], Base64.NO_WRAP)
        val ciphertext = Base64.decode(parts[2], Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        cipher.doFinal(ciphertext)
    }.getOrNull()

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private companion object {
        const val PREFS = "telegram_secure"
        const val KEY_API_ID = "api_id"
        const val KEY_API_HASH = "api_hash"
        const val KEY_DB_KEY = "db_key"
        const val KEY_ALIAS = "dastur_telegram_secret_v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
