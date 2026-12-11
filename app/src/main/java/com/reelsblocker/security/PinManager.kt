package com.reelsblocker.security

import com.reelsblocker.core.TimeAnchor
import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.data.model.PinSlot
import com.reelsblocker.data.model.VaultData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.security.auth.DestroyFailedException

/**
 * Multi-slot PIN hashing/verification plus the global brute-force policy.
 *
 * Buffer ownership: functions here never wipe the caller's PIN [CharArray] — the caller
 * (LockController) owns it and wipes it in a finally block. Every buffer created here
 * (derived keys, PBEKeySpec password copy) is wiped before returning.
 */
class PinManager(
    private val random: SecureRandom = SecureRandom(),
) {

    /** Format rule is public (shown in the UI), so checking it leaks nothing. */
    fun isValidPinFormat(pin: CharArray): Boolean =
        pin.size in MIN_PIN_LENGTH..MAX_PIN_LENGTH && pin.all { it in '0'..'9' }

    /** Hashes [pin] with a fresh 16-byte salt. Runs on [Dispatchers.Default]. */
    suspend fun createSlot(
        label: String,
        pin: CharArray,
        createdAtEpochMs: Long,
        id: UUID = UUID.randomUUID(),
    ): PinSlot = withContext(Dispatchers.Default) {
        require(isValidPinFormat(pin)) { "PIN format invalid" }
        val salt = ByteArray(SALT_LENGTH_BYTES).also { random.nextBytes(it) }
        val hash = derive(pin, salt)
        PinSlot(
            id = id,
            label = label,
            salt = salt,
            hash = hash,
            createdAtEpochMs = createdAtEpochMs,
        )
    }

    /** Re-hashes [pin] for an existing slot with a NEW salt (used by "Change PIN"). */
    suspend fun rehash(slot: PinSlot, pin: CharArray): PinSlot =
        createSlot(
            label = slot.label,
            pin = pin,
            createdAtEpochMs = slot.createdAtEpochMs,
            id = slot.id,
        )

    /**
     * Checks [pin] against EVERY slot — no early exit — with constant-time comparison, so the
     * time taken does not reveal which slot (if any) matched. With zero slots a dummy derivation
     * runs so timing does not reveal that either.
     *
     * @return the first matching slot, or null.
     */
    suspend fun findMatchingSlot(pin: CharArray, slots: List<PinSlot>): PinSlot? =
        withContext(Dispatchers.Default) {
            if (slots.isEmpty()) {
                derive(pin, ByteArray(SALT_LENGTH_BYTES)).wipe()
                return@withContext null
            }
            var matched: PinSlot? = null
            for (slot in slots) {
                val candidate = derive(pin, slot.salt)
                try {
                    val equal = MessageDigest.isEqual(candidate, slot.hash)
                    if (equal && matched == null) matched = slot
                } finally {
                    candidate.wipe()
                }
            }
            matched
        }

    private fun derive(pin: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin, salt, PBKDF2_ITERATIONS, DERIVED_KEY_LENGTH_BITS)
        try {
            val key = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec)
            try {
                return key.encoded ?: throw IllegalStateException("PBKDF2 produced no key")
            } finally {
                destroyQuietly(key)
            }
        } finally {
            spec.clearPassword()
        }
    }

    private fun destroyQuietly(key: SecretKey) {
        try {
            key.destroy()
        } catch (e: DestroyFailedException) {
            // Most JCA providers do not support destroy(); the encoded copy is wiped by callers.
        }
    }

    companion object {
        const val MAX_SLOTS: Int = 5
        const val MIN_PIN_LENGTH: Int = 6
        const val MAX_PIN_LENGTH: Int = 12
        const val MAX_LABEL_LENGTH: Int = 24

        const val PBKDF2_ALGORITHM: String = "PBKDF2WithHmacSHA256"
        const val PBKDF2_ITERATIONS: Int = 150_000
        const val SALT_LENGTH_BYTES: Int = 16
        const val DERIVED_KEY_LENGTH_BITS: Int = 256

        /** Wrong PINs allowed before the first cooldown. */
        const val FREE_ATTEMPTS: Int = 5

        /** Cooldown ladder: 5th wrong -> 1m, 6th -> 5m, 7th -> 30m, 8th and later -> 2h. */
        val LOCKOUT_LADDER_MS: LongArray = longArrayOf(
            60_000L,
            5 * 60_000L,
            30 * 60_000L,
            2 * 60 * 60_000L,
        )

        /** Cooldown to apply after the [failedAttempts]-th consecutive wrong PIN (0 = none). */
        fun lockoutDurationFor(failedAttempts: Int): Long {
            if (failedAttempts < FREE_ATTEMPTS) return 0L
            val tier = (failedAttempts - FREE_ATTEMPTS).coerceAtMost(LOCKOUT_LADDER_MS.lastIndex)
            return LOCKOUT_LADDER_MS[tier]
        }

        /** Remaining cooldown in ms (0 = PIN entry allowed). Monotonic clock only. */
        fun lockoutRemainingMs(vault: VaultData, now: TimeAnchor): Long {
            val until = vault.pinLockoutUntilElapsedMs ?: return 0L
            return (until - now.elapsedMs).coerceAtLeast(0L)
        }

        /** Records one wrong PIN atomically into the vault and starts a cooldown if due. */
        fun applyFailedAttempt(vault: VaultData, now: TimeAnchor): VaultData {
            val failures = vault.pinFailedAttempts + 1
            val lockoutMs = lockoutDurationFor(failures)
            val updated = vault.copy(
                pinFailedAttempts = failures,
                pinLockoutRemainingMs = lockoutMs,
                pinLockoutUntilElapsedMs = if (lockoutMs > 0L) now.elapsedMs + lockoutMs else null,
                anchorBootCount = now.bootCount,
            )
            val message = if (lockoutMs > 0L) {
                "Wrong PIN ($failures in a row) -> PIN entry paused ${formatDuration(lockoutMs)}"
            } else {
                "Wrong PIN ($failures in a row)"
            }
            return updated.withLog(message, CommandSource.FRIEND_PIN, now)
        }

        /** Clears the brute-force counters (successful unlock). */
        fun clearFailures(vault: VaultData): VaultData = vault.copy(
            pinFailedAttempts = 0,
            pinLockoutRemainingMs = 0L,
            pinLockoutUntilElapsedMs = null,
        )

        fun formatDuration(ms: Long): String {
            val totalMinutes = (ms + 59_999L) / 60_000L
            val hours = totalMinutes / 60
            val minutes = totalMinutes % 60
            return when {
                hours > 0 && minutes > 0 -> "${hours}h ${minutes}m"
                hours > 0 -> "${hours}h"
                else -> "${minutes}m"
            }
        }
    }
}
