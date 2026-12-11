package com.reelsblocker.data.model

import com.reelsblocker.core.TimeAnchor
import com.reelsblocker.core.UNKNOWN_BOOT_COUNT
import kotlinx.serialization.Serializable

/**
 * The entire persistent state of the app. Serialized to one JSON byte array, encrypted as a
 * single AES-256-GCM blob and written atomically, so no field can ever be rolled back or edited
 * independently of the others.
 *
 * Timing fields:
 *  - [lockExpiresAtElapsedMs] / [pinLockoutUntilElapsedMs] are SystemClock.elapsedRealtime()
 *    deadlines, valid only within the boot identified by [anchorBootCount].
 *  - [lockRemainingMs] / [pinLockoutRemainingMs] are checkpointed remaining durations (at least
 *    every 60 s and on shutdown) used to rebuild those deadlines after a reboot, so a reboot can
 *    only ever extend — never shorten — a timed lock or a PIN cooldown.
 */
@Serializable
data class VaultData(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val userId: String,
    val userName: String = "",
    val lockState: LockState = LockState.ONBOARDING,
    val lockMode: LockMode = LockMode.NONE,
    val lockRemainingMs: Long = 0L,
    val lockExpiresAtElapsedMs: Long? = null,
    val pinSlots: List<PinSlot> = emptyList(),
    val pinFailedAttempts: Int = 0,
    val pinLockoutRemainingMs: Long = 0L,
    val pinLockoutUntilElapsedMs: Long? = null,
    val trustedFriends: List<TrustedFriend> = emptyList(),
    val activityLog: List<ActivityLogEntry> = emptyList(),
    val anchorBootCount: Int = UNKNOWN_BOOT_COUNT,
) {

    /** True if at least one way exists to get back out of ARMED_LOCKED. */
    val hasUnlockMethod: Boolean
        get() = pinSlots.isNotEmpty() || trustedFriends.isNotEmpty()

    /** Returns a copy with [message] prepended to the log (newest first, capped). */
    fun withLog(message: String, source: CommandSource, at: TimeAnchor): VaultData {
        val entry = ActivityLogEntry(atEpochMs = at.epochMs, message = message, source = source)
        return copy(activityLog = (listOf(entry) + activityLog).take(MAX_LOG_ENTRIES))
    }

    override fun toString(): String =
        "VaultData(schema=$schemaVersion, state=$lockState, mode=$lockMode, slots=${pinSlots.size})"

    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
        const val MAX_LOG_ENTRIES: Int = 50

        /** First-run state. */
        fun fresh(userId: String, at: TimeAnchor): VaultData =
            VaultData(userId = userId, anchorBootCount = at.bootCount)
                .withLog("Setup started", CommandSource.SYSTEM, at)

        /**
         * In-memory state used when an existing vault cannot be decrypted / authenticated.
         * Never persisted (the original ciphertext is left untouched so a transient Keystore
         * failure can recover on the next start).
         */
        fun failClosed(at: TimeAnchor): VaultData =
            VaultData(
                userId = "unavailable",
                lockState = LockState.ARMED_LOCKED,
                lockMode = LockMode.MANUAL,
                anchorBootCount = at.bootCount,
            ).withLog("Vault integrity check failed -> locked (fail-closed)", CommandSource.SYSTEM, at)
    }
}
