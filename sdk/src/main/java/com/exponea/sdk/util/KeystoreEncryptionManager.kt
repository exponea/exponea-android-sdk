package com.exponea.sdk.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.exponea.sdk.preferences.ExponeaPreferences
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Manages AES-256-GCM encryption/decryption backed by the Android Keystore.
 *
 * The AES key is stored directly in the Keystore.
 *
 * All public methods return null on failure so callers can fall back to unencrypted storage.
 */
internal class KeystoreEncryptionManager(
    private val prefs: ExponeaPreferences,
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) {
    companion object {
        private const val DEFAULT_KEY_ALIAS = "exponea_auth_token_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val GCM_TAG_LENGTH = 128
        private const val SEPARATOR = ":"
        private const val LEGACY_PREF_WRAPPED_AES_KEY = "exponea_wrapped_aes_key"
    }

    private val legacyRsaKeyAlias = "${keyAlias}_rsa"

    private val keyStore: KeyStore? by lazy {
        try {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        } catch (e: Exception) {
            Logger.e(this, "$ANDROID_KEYSTORE unavailable: ${e.message}")
            null
        }
    }

    @Synchronized
    fun encrypt(plaintext: String): String? {
        return try {
            val key = getOrCreateAesKey()
            if (key != null) {
                encryptWith(key, plaintext)
            } else {
                Logger.w(this, "Key unavailable, attempting key regeneration")
                tryRegenerateAndEncrypt(plaintext)
            }
        } catch (e: Exception) {
            Logger.w(this, "Encryption failed, attempting key regeneration: ${e.message}")
            tryRegenerateAndEncrypt(plaintext)
        }
    }

    @Synchronized
    fun decrypt(encoded: String): String? {
        return try {
            val parts = encoded.split(SEPARATOR)

            if (parts.size != 2) {
                Logger.w(this, "Decryption failed: malformed input (expected iv:ciphertext)")
                return null
            }

            val key = getAesKey() ?: run {
                Logger.e(this, "Decryption failed: AES key unavailable")
                return null
            }

            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            Logger.e(this, "Decryption failed: ${e.message}")
            null
        }
    }

    @Synchronized
    fun deleteKey() {
        try {
            keyStore?.let {
                it.deleteEntry(keyAlias)
                // Entries written by SDK versions that supported API 21-22; nothing reads them anymore.
                it.deleteEntry(legacyRsaKeyAlias)
            }
        } catch (e: Exception) {
            Logger.e(this, "Failed to delete Keystore entries: ${e.message}")
        }
        prefs.remove(LEGACY_PREF_WRAPPED_AES_KEY)
    }

    private fun getOrCreateAesKey(): SecretKey? {
        return getAesKey() ?: generateAesKey()
    }

    private fun getAesKey(): SecretKey? {
        return try {
            keyStore?.getKey(keyAlias, null) as? SecretKey
        } catch (e: Exception) {
            Logger.e(this, "Failed to retrieve Keystore AES key: ${e.message}")
            null
        }
    }

    private fun generateAesKey(): SecretKey? {
        return try {
            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE
            )
            keyGenerator.init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )

            keyGenerator.generateKey()
        } catch (e: Exception) {
            Logger.e(this, "Failed to generate Keystore AES key: ${e.message}")
            null
        }
    }

    private fun encryptWith(key: SecretKey, plaintext: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)

        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

        val ivEncoded = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctEncoded = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        return "$ivEncoded$SEPARATOR$ctEncoded"
    }

    private fun tryRegenerateAndEncrypt(plaintext: String): String? {
        deleteKey()

        return try {
            val key = generateAesKey() ?: run {
                Logger.e(this, "Key regeneration failed: unable to create new AES key")
                return null
            }
            encryptWith(key, plaintext)
        } catch (e: Exception) {
            Logger.e(this, "Key regeneration and encryption failed: ${e.message}")
            null
        }
    }
}
