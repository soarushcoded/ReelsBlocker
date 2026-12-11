package com.reelsblocker.data.vault

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.reelsblocker.core.SafeLog
import com.reelsblocker.data.model.VaultData
import com.reelsblocker.security.wipe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.Base64

private val Context.secureVaultDataStore: DataStore<Preferences> by preferencesDataStore(
    name = EncryptedVault.DATASTORE_NAME,
)

/** Why an existing vault could not be opened. */
enum class VaultError {
    /** GCM tag check failed or the blob is malformed: modified or corrupted ciphertext. */
    DECRYPTION_FAILED,

    /** A vault blob exists but its Keystore key is gone. */
    KEY_MISSING,

    /** DataStore file exists but cannot be read/parsed. */
    STORAGE_UNREADABLE,

    /** Decrypted fine but the JSON does not match the schema. */
    SCHEMA_INVALID,
}

sealed interface VaultLoadResult {
    /** No vault has ever been written (first run). */
    data object Empty : VaultLoadResult

    data class Loaded(val data: VaultData) : VaultLoadResult

    /** A vault exists but cannot be trusted. Caller MUST fail closed and MUST NOT overwrite it. */
    data class Corrupted(val error: VaultError) : VaultLoadResult
}

/**
 * Single-blob encrypted vault on top of Preferences DataStore.
 *
 * The whole [VaultData] is one encrypted value under one key. DataStore writes go to a temp file
 * that is atomically renamed, so a crash mid-write leaves either the old or the new vault, never
 * a mix. Only one DataStore instance exists per process (property delegate).
 */
class EncryptedVault(
    context: Context,
    private val cipher: KeystoreCipher,
    private val json: Json = VaultJson,
) {

    private val dataStore: DataStore<Preferences> = context.applicationContext.secureVaultDataStore

    suspend fun load(): VaultLoadResult = withContext(Dispatchers.IO) {
        val prefs = try {
            dataStore.data.first()
        } catch (e: IOException) {
            // Includes androidx.datastore.core.CorruptionException.
            SafeLog.w("Vault storage unreadable", e)
            return@withContext VaultLoadResult.Corrupted(VaultError.STORAGE_UNREADABLE)
        }

        val encoded = prefs[BLOB_KEY] ?: return@withContext VaultLoadResult.Empty

        val blob = try {
            Base64.getDecoder().decode(encoded)
        } catch (e: IllegalArgumentException) {
            return@withContext VaultLoadResult.Corrupted(VaultError.DECRYPTION_FAILED)
        }

        val plaintext = try {
            cipher.decrypt(blob)
        } catch (e: VaultKeyMissingException) {
            SafeLog.w("Vault key missing")
            return@withContext VaultLoadResult.Corrupted(VaultError.KEY_MISSING)
        } catch (e: VaultIntegrityException) {
            SafeLog.w("Vault authentication failed", e)
            return@withContext VaultLoadResult.Corrupted(VaultError.DECRYPTION_FAILED)
        } finally {
            blob.wipe()
        }

        try {
            val data = json.decodeFromString(VaultData.serializer(), plaintext.decodeToString())
            VaultLoadResult.Loaded(data)
        } catch (e: SerializationException) {
            SafeLog.w("Vault schema invalid", e)
            VaultLoadResult.Corrupted(VaultError.SCHEMA_INVALID)
        } catch (e: IllegalArgumentException) {
            SafeLog.w("Vault schema invalid", e)
            VaultLoadResult.Corrupted(VaultError.SCHEMA_INVALID)
        } finally {
            plaintext.wipe()
        }
    }

    /**
     * Encrypts and atomically replaces the vault.
     * @throws Exception (Keystore or IO) — the previous vault is left intact on failure.
     */
    suspend fun save(data: VaultData) {
        withContext(Dispatchers.IO) {
            val plaintext = json.encodeToString(VaultData.serializer(), data).encodeToByteArray()
            val blob = try {
                cipher.encrypt(plaintext)
            } finally {
                plaintext.wipe()
            }
            val encoded = try {
                Base64.getEncoder().encodeToString(blob)
            } finally {
                blob.wipe()
            }
            dataStore.edit { prefs -> prefs[BLOB_KEY] = encoded }
        }
    }

    companion object {
        const val DATASTORE_NAME: String = "secure_vault_v1"
        private val BLOB_KEY = stringPreferencesKey("vault_blob_v1")

        /** Lenient on unknown keys so newer schema fields (Release 2) don't break older reads. */
        val VaultJson: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
