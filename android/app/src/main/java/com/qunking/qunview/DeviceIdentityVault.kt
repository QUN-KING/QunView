package com.qunking.qunview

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

/**
 * Keeps long-lived owner/viewer authentication tokens encrypted with a non-exportable
 * Android Keystore AES-256-GCM key. Migrates legacy app-private plaintext preferences
 * once, then removes the plaintext copy.
 */
internal object DeviceIdentityVault {
    private const val ANDROID_KEY_STORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "com.qunking.qunview.device-identity.v1"
    private const val SECURE_PREFS = "qunview_identity_secure"
    private const val LEGACY_PREFS = "qunview_identity"
    private const val IV_LENGTH_BYTES = 12
    private const val TAG_LENGTH_BITS = 128

    @Synchronized
    fun getOrCreate(context: Context, name: String, byteCount: Int): String {
        require(name.matches(Regex("^[a-zA-Z0-9_]{1,64}$")))
        require(byteCount in 16..64)

        val secure = context.getSharedPreferences(SECURE_PREFS, Context.MODE_PRIVATE)
        val legacy = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val stored = secure.getString(name, null)
        if (stored != null) {
            val token = decrypt(getKey(), stored)
            require(token.matches(Regex("^[a-f0-9]{${byteCount * 2}}$"))) {
                "Stored QunView device identity is invalid"
            }
            // Also finish cleanup if a previous migration saved ciphertext but failed
            // while removing the legacy plaintext preference.
            check(legacy.edit().remove(name).commit()) {
                "Unable to remove legacy QunView device identity"
            }
            return token
        }

        val oldToken = legacy.getString(name, null)
        val token = if (oldToken != null && oldToken.matches(Regex("^[a-f0-9]{${byteCount * 2}}$"))) {
            oldToken
        } else {
            ByteArray(byteCount).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
        }

        val encrypted = encrypt(getKey(), token)
        check(secure.edit().putString(name, encrypted).commit()) {
            "Unable to securely save QunView device identity"
        }
        // Remove the plaintext copy only after the encrypted value is durably stored.
        check(legacy.edit().remove(name).commit()) {
            "Unable to remove legacy QunView device identity"
        }
        return token
    }

    private fun getKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(key: SecretKey, plaintext: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + ciphertext
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(key: SecretKey, encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        require(combined.size > IV_LENGTH_BYTES) { "Encrypted device identity is incomplete" }
        val iv = combined.copyOfRange(0, IV_LENGTH_BYTES)
        val ciphertext = combined.copyOfRange(IV_LENGTH_BYTES, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        return cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    }
}
