package com.reelsblocker.state

import com.reelsblocker.data.model.CommandSource

/**
 * The v2 extension seam. Every lock-state change from outside the PIN flow goes through
 * [LockController.dispatch] as one of these commands.
 *
 * Release 2 drops in by having its BLE layer authenticate a friend (X25519-paired,
 * AES-256-GCM, Approve/Deny on this phone) and then dispatch one of these with
 * [CommandSource.BLE] and the friend's label — no change to v1 code is needed.
 */
sealed interface LockCommand {
    val source: CommandSource
    val actorLabel: String

    /**
     * ARMED_LOCKED -> ARMED_UNLOCKED. Accepted from [CommandSource.BLE] only: local UI unlocks
     * must go through [LockController.unlockWithPin], and timed expiry is internal.
     */
    data class Unlock(
        override val source: CommandSource,
        override val actorLabel: String,
    ) : LockCommand

    /** ARMED_UNLOCKED -> ARMED_LOCKED (MANUAL). No PIN required. */
    data class LockManual(
        override val source: CommandSource,
        override val actorLabel: String,
    ) : LockCommand

    /** ARMED_UNLOCKED -> ARMED_LOCKED (TIMED) for [durationMinutes]. No PIN required. */
    data class LockTimed(
        override val source: CommandSource,
        override val actorLabel: String,
        val durationMinutes: Int,
    ) : LockCommand
}

/** Outcome of a command. */
sealed interface CommandResult {
    data object Success : CommandResult
    data class Rejected(val reason: RejectReason) : CommandResult
}

/** Outcome of a Friend PIN unlock attempt. */
sealed interface PinUnlockResult {
    data class Unlocked(val friendLabel: String) : PinUnlockResult

    /**
     * @property attemptsBeforeCooldown wrong PINs left before a cooldown starts (0 if one has).
     * @property cooldownMs cooldown just started (0 if none).
     */
    data class WrongPin(
        val failedAttempts: Int,
        val attemptsBeforeCooldown: Int,
        val cooldownMs: Long,
    ) : PinUnlockResult

    data class CoolingDown(val remainingMs: Long) : PinUnlockResult
    data object NotLocked : PinUnlockResult
    data object InvalidFormat : PinUnlockResult
    data class Failed(val reason: RejectReason) : PinUnlockResult
}
