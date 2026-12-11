package com.reelsblocker.data.vault

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import com.reelsblocker.core.SafeLog
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/** Thrown when an existing vault blob cannot be authenticated/decrypted. */
class VaultIntegrityException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/** Thrown when a vault blob exists but the Keystore key that sealed it is gone. */
class VaultKeyMissingException : Exception("Vault key missing")

enum class KeySecurityLevel { STRONGBOX, TEE, SOFTWARE, UNKNOWN }

/**
 * AES-256-GCM sealing with ONE Android Keystore key ([KEY_ALIAS]) for the app's whole lifetime.
 *
 * Blob layout: [1 byte format version][12 byte IV][ciphertext || 16 byte GCM tag]
 *
 *  - The key never leaves secure hardware (StrongBox if available, otherwise TEE).
 *  - setRandomizedEncryptionRequired(true): Keystore generates a fresh 12-byte IV for every
 *    encryption; IV reuse is impossible.
 *  - AAD binds every blob to "<packageName>:vault:v1".
 */
class KeystoreCipher(packageName: String) {

    private val aad: ByteArray = "$packageName:vault:v1".toByteArray(Charsets.UTF_8)
    private val keyLock = Any()

    fun hasKey(): Boolean = try {
        keyStore().containsAlias(KEY_ALIAS)
    } catch (e: GeneralSecurityException) {
        false
    }

    /** Encrypts [plaintext]. Creates the key on first use. Does not modify [plaintext]. */
    fun encrypt(plaintext: ByteArray): ByteArray {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        if (iv == null || iv.size != IV_LENGTH_BYTES) {
            throw GeneralSecurityException("Unexpected IV from Keystore")
        }
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        return ByteBuffer.allocate(1 + IV_LENGTH_BYTES + ciphertext.size)
            .put(FORMAT_VERSION)
            .put(iv)
            .put(ciphertext)
            .array()
    }

    /**
     * Decrypts and authenticates [blob]. Never creates a key: a missing key means the blob can
     * never be opened again, which the caller must treat as tampering (fail-closed).
     *
     * The returned array holds vault plaintext — the caller must wipe it.
     */
    fun decrypt(blob: ByteArray): ByteArray {
        if (blob.size < 1 + IV_LENGTH_BYTES + GCM_TAG_LENGTH_BYTES) {
            throw VaultIntegrityException("Blob too short")
        }
        if (blob[0] != FORMAT_VERSION) {
            throw VaultIntegrityException("Unknown blob format")
        }
        val key = existingKey() ?: throw VaultKeyMissingException()
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, blob, 1, IV_LENGTH_BYTES),
            )
            cipher.updateAAD(aad)
            val offset = 1 + IV_LENGTH_BYTES
            return cipher.doFinal(blob, offset, blob.size - offset)
        } catch (e: AEADBadTagException) {
            throw VaultIntegrityException("GCM authentication failed", e)
        } catch (e: GeneralSecurityException) {
            throw VaultIntegrityException("Decryption failed", e)
        } catch (e: ProviderException) {
            throw VaultIntegrityException("Keystore provider failure", e)
        }
    }

    /** Reports where the vault key actually lives (for the dashboard). */
    fun keySecurityLevel(): KeySecurityLevel {
        val key = existingKey() ?: return KeySecurityLevel.UNKNOWN
        return try {
            val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
            val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
            when (info.securityLevel) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeySecurityLevel.STRONGBOX
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> KeySecurityLevel.TEE
                KeyProperties.SECURITY_LEVEL_SOFTWARE -> KeySecurityLevel.SOFTWARE
                else -> KeySecurityLevel.UNKNOWN
            }
        } catch (e: GeneralSecurityException) {
            KeySecurityLevel.UNKNOWN
        } catch (e: ClassCastException) {
            KeySecurityLevel.UNKNOWN
        }
    }

    private fun keyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun existingKey(): SecretKey? = try {
        keyStore().getKey(KEY_ALIAS, null) as? SecretKey
    } catch (e: GeneralSecurityException) {
        null
    }

    private fun getOrCreateKey(): SecretKey = synchronized(keyLock) {
        existingKey() ?: generateKey()
    }

    private fun generateKey(): SecretKey = try {
        generate(strongBox = true)
    } catch (e: ProviderException) {
        // StrongBoxUnavailableException is a ProviderException; some OEM builds throw a plain
        // ProviderException when the secure element is busy. Fall back to the TEE.
        SafeLog.w("StrongBox unavailable, using TEE-backed key", e)
        generate(strongBox = false)
    }

    private fun generate(strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .setIsStrongBoxBacked(strongBox)
            .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val KEY_ALIAS: String = "reels_blocker_vault_key_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8
        private const val FORMAT_VERSION: Byte = 1
    }
}
