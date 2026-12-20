package dev.rxzone.one.hotspot

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import dev.rxzone.one.handler.MmkvManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class HotspotProxyCredentials(
    val username: String,
    val password: String,
) {
    fun matches(candidateUsername: ByteArray, candidatePassword: ByteArray): Boolean {
        val expectedUsername = username.toByteArray(StandardCharsets.UTF_8)
        val expectedPassword = password.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(expectedUsername, candidateUsername) &&
            MessageDigest.isEqual(expectedPassword, candidatePassword)
    }
}

/**
 * Stores AES-GCM ciphertext under noBackupFilesDir and keeps the non-exportable
 * AES key in Android Keystore. Secret files are excluded from Android backup.
 */
internal object HotspotCredentialStore {
    private const val KEY_ALIAS = "rxzone.hotspot.credentials.v1"
    private const val CIPHER_PREFIX = "v1"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12

    @Volatile
    private var storageDirectory: File? = null

    fun initialize(context: Context) {
        val directory = File(context.noBackupFilesDir, "hotspot_credentials")
        check(directory.exists() || directory.mkdirs()) {
            "Unable to initialize hotspot credential storage."
        }
        storageDirectory = directory
    }

    fun savePair(storageKey: String, username: String, password: String): String? {
        if (username.isBlank() && password.isBlank()) {
            clear(storageKey)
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
        withStorageLock {
            val file = fileFor(storageKey)
            if (file.exists()) {
                AtomicFile(file).delete()
                check(!file.exists()) { "Unable to clear hotspot credentials." }
            }
            MmkvManager.encodeSettings(storageKey, "")
        }
    }

    private fun store(storageKey: String, plaintext: ByteArray) {
        withStorageLock {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(storageKey.toByteArray(StandardCharsets.UTF_8))
            val ciphertext = cipher.doFinal(plaintext)
            val encoded = listOf(
                CIPHER_PREFIX,
                Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
                Base64.encodeToString(ciphertext, Base64.NO_WRAP),
            ).joinToString(":")
            val atomicFile = AtomicFile(fileFor(storageKey))
            val output = atomicFile.startWrite()
            try {
                output.write(encoded.toByteArray(StandardCharsets.UTF_8))
                atomicFile.finishWrite(output)
            } catch (error: Throwable) {
                atomicFile.failWrite(output)
                throw error
            }
            // Remove ciphertext/plaintext written by the previous MMKV-backed implementation.
            MmkvManager.encodeSettings(storageKey, "")
        }
    }

    private fun load(storageKey: String): ByteArray? = withStorageLock {
        val file = fileFor(storageKey)
        if (file.exists()) {
            return@withStorageLock decrypt(storageKey, AtomicFile(file).readFully().toString(StandardCharsets.UTF_8))
        }

        // Migrate values created by the earlier MMKV-backed implementation.
        val legacy = MmkvManager.decodeSettingsString(storageKey)?.takeIf { it.isNotBlank() }
            ?: return@withStorageLock null
        if (!legacy.startsWith("$CIPHER_PREFIX:")) {
            return@withStorageLock legacy.toByteArray(StandardCharsets.UTF_8)
        }
        val plaintext = decrypt(storageKey, legacy)
        val atomicFile = AtomicFile(file)
        val output = atomicFile.startWrite()
        try {
            output.write(legacy.toByteArray(StandardCharsets.UTF_8))
            atomicFile.finishWrite(output)
        } catch (error: Throwable) {
            atomicFile.failWrite(output)
            throw error
        }
        MmkvManager.encodeSettings(storageKey, "")
        plaintext
    }

    private fun decrypt(storageKey: String, encoded: String): ByteArray {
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

    private fun fileFor(storageKey: String): File {
        val directory = storageDirectory
            ?: throw IllegalStateException("Hotspot credential storage is not initialized.")
        val name = MessageDigest.getInstance("SHA-256")
            .digest(storageKey.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "$name.bin")
    }

    private fun <T> withStorageLock(block: () -> T): T = synchronized(this) {
        val directory = storageDirectory
            ?: throw IllegalStateException("Hotspot credential storage is not initialized.")
        val lockFile = File(directory, ".lock")
        RandomAccessFile(lockFile, "rw").use { randomAccessFile ->
            randomAccessFile.channel.use { channel ->
                channel.lock().use { block() }
            }
        }
    }

    private fun getOrCreateKey(): SecretKey {
        getExistingKey()?.let { return it }
        val directory = storageDirectory
            ?: throw IllegalStateException("Hotspot credential storage is not initialized.")
        check(directory.listFiles()?.none { it.extension == "bin" && it.length() > 0L } != false) {
            "Hotspot credential encryption key is missing. Clear all stored hotspot credentials before creating new ones."
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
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
    }

    private fun getExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    }
}
