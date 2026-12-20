package dev.rxzone.one.hotspot

import android.util.Base64
import dev.rxzone.one.handler.MmkvManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

internal data class HotspotProxyCredentials(
    val username: String,
    val password: String,
) {
    fun matches(candidateUsername: ByteArray, candidatePassword: ByteArray): Boolean {
        val expectedUsername = username.toByteArray(StandardCharsets.UTF_8)
        val expectedPassword = password.toByteArray(StandardCharsets.UTF_8)
        return java.security.MessageDigest.isEqual(expectedUsername, candidateUsername) &&
            java.security.MessageDigest.isEqual(expectedPassword, candidatePassword)
    }
}

/**
 * Stores hotspot-client credentials as AES-GCM ciphertext in MMKV.
 * The AES key is non-exportable and held by Android Keystore.
 */
internal object HotspotCredentialStore {
    private const val KEY_ALIAS = "rxzone.hotspot.credentials.v1"
    private const val CIPHER_PREFIX = "v1"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12

    fun savePair(storageKey: String, username: String, password: String): String? {
        if (username.isBlank() && password.isBlank()) {
            MmkvManager.encodeSettings(storageKey, "")
            return null
        }
        if (username.isBlank() || password.isBlank()) {
            return "Enter both username and password, or leave both blank to disable authentication."
        }
        val usernameBytes = username.toByteArray(StandardCharsets.UTF_8)
        val passwordBytes = password.toByteArray(StandardCharsets.UTF_8)
        if (usernameBytes.size !in 1..255 || passwordBytes.size !in 1..255) {
            return "Username and password must each be 1 to 255 UTF-8 bytes."
        }
        val payload = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeShort(usernameBytes.size)
                output.write(usernameBytes)
                output.writeShort(passwordBytes.size)
                output.write(passwordBytes)
            }
            bytes.toByteArray()
        }
        store(storageKey, payload)
        return null
    }

    fun loadPair(storageKey: String): HotspotProxyCredentials? {
        val payload = load(storageKey) ?: return null
        DataInputStream(ByteArrayInputStream(payload)).use { input ->
            val usernameLength = input.readUnsignedShort()
            require(usernameLength in 1..255) { "Stored hotspot username is invalid." }
            val username = ByteArray(usernameLength).also(input::readFully)
            val passwordLength = input.readUnsignedShort()
            require(passwordLength in 1..255) { "Stored hotspot password is invalid." }
            val password = ByteArray(passwordLength).also(input::readFully)
            require(input.available() == 0) { "Stored hotspot credentials are malformed." }
            return HotspotProxyCredentials(
                String(username, StandardCharsets.UTF_8),
                String(password, StandardCharsets.UTF_8),
            )
        }
    }

    fun saveSecret(storageKey: String, value: String) {
        store(storageKey, value.toByteArray(StandardCharsets.UTF_8))
    }

    fun loadSecret(storageKey: String): String? =
        load(storageKey)?.toString(StandardCharsets.UTF_8)

    fun clear(storageKey: String) {
        MmkvManager.encodeSettings(storageKey, "")
    }

    private fun store(storageKey: String, plaintext: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(storageKey.toByteArray(StandardCharsets.UTF_8))
        val ciphertext = cipher.doFinal(plaintext)
        val encoded = listOf(
            CIPHER_PREFIX,
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
            Base64.encodeToString(ciphertext, Base64.NO_WRAP),
        ).joinToString(":")
        check(MmkvManager.encodeSettings(storageKey, encoded)) {
            "Unable to persist encrypted hotspot credentials."
        }
    }

    private fun load(storageKey: String): ByteArray? {
        val encoded = MmkvManager.decodeSettingsString(storageKey)?.takeIf { it.isNotBlank() } ?: return null
        val parts = encoded.split(':')
        require(parts.size == 3 && parts[0] == CIPHER_PREFIX) {
            "Stored hotspot credentials have an unsupported format."
        }
        val key = getExistingKey() ?: throw IllegalStateException(
            "Hotspot credential encryption key is missing. Clear and re-enter the credentials."
        )
        val iv = Base64.decode(parts[1], Base64.NO_WRAP)
        require(iv.size == GCM_IV_BYTES) { "Stored hotspot credential IV is invalid." }
        val ciphertext = Base64.decode(parts[2], Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(storageKey.toByteArray(StandardCharsets.UTF_8))
        return cipher.doFinal(ciphertext)
    }

    private fun getOrCreateKey(): SecretKey =
        getExistingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            generateKey()
        }

    private fun getExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    }
}
