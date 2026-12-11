package com.reelsblocker.state

import com.reelsblocker.data.model.ActivityLogEntry
import com.reelsblocker.data.model.LockMode
import com.reelsblocker.data.model.LockState
import com.reelsblocker.data.model.VaultData
import com.reelsblocker.data.vault.KeySecurityLevel
import com.reelsblocker.data.vault.VaultError
import com.reelsblocker.security.PinManager
import java.util.UUID

/** What the UI may know about a PIN slot: never salt or hash. */
data class PinSlotSummary(
    val id: UUID,
    val label: String,
    val createdAtEpochMs: Long,
)

/** What the UI may know about a paired friend: never the shared secret. */
data class TrustedFriendSummary(
    val userId: UUID,
    val name: String,
    val allowInstantLock: Boolean,
    val pairedAtEpochMs: Long,
    /** elapsedRealtime deadline of a pending protected removal, or null. */
    val removalCooldownUntilElapsedMs: Long?,
    /** Checkpointed remainder of a pending removal (used if the deadline is not set). */
    val removalCooldownRemainingMs: Long,
) {
    val isRemovalPending: Boolean
        get() = removalCooldownUntilElapsedMs != null || removalCooldownRemainingMs > 0L

    fun removalRemainingMs(nowElapsedMs: Long): Long {
        val deadline = removalCooldownUntilElapsedMs ?: return removalCooldownRemainingMs
        return (deadline - nowElapsedMs).coerceAtLeast(0L)
    }
}

/**
 * Immutable, secret-free projection of the vault for the UI and the accessibility service.
 */
data class LockUiState(
    val isLoaded: Boolean = false,
    val lockState: LockState = LockState.ONBOARDING,
    val lockMode: LockMode = LockMode.NONE,
    val lockExpiresAtElapsedMs: Long? = null,
    val userName: String = "",
    val pinSlots: List<PinSlotSummary> = emptyList(),
    val trustedFriendCount: Int = 0,
    val trustedFriends: List<TrustedFriendSummary> = emptyList(),
    val pinFailedAttempts: Int = 0,
    val pinLockoutUntilElapsedMs: Long? = null,
    val recentActivity: List<ActivityLogEntry> = emptyList(),
    val vaultError: VaultError? = null,
    val persistenceDegraded: Boolean = false,
    val keySecurityLevel: KeySecurityLevel = KeySecurityLevel.UNKNOWN,
) {
    val isArmed: Boolean
        get() = lockState != LockState.ONBOARDING

    val isLocked: Boolean
        get() = lockState == LockState.ARMED_LOCKED

    /** Lock Reels button: enabled when unlocked and at least one unlock method exists. */
    val canLock: Boolean
        get() = vaultError == null &&
            lockState == LockState.ARMED_UNLOCKED &&
            (pinSlots.isNotEmpty() || trustedFriendCount > 0)

    val canManagePins: Boolean
        get() = vaultError == null && lockState != LockState.ARMED_LOCKED

    val canAddPin: Boolean
        get() = canManagePins && pinSlots.size < PinManager.MAX_SLOTS

    /** Pairing, Allow Instant Lock and immediate removal are only possible while not locked. */
    val canManageFriends: Boolean
        get() = vaultError == null && lockState != LockState.ARMED_LOCKED

    /** Arming needs at least one recovery method: a Friend PIN or a paired friend. */
    val hasRecoveryMethod: Boolean
        get() = pinSlots.isNotEmpty() || trustedFriendCount > 0

    /** "Disable Device Admin" is offered only while unlocked. */
    val canDisableDeviceAdmin: Boolean
        get() = vaultError == null && lockState == LockState.ARMED_UNLOCKED

    fun lockRemainingMs(nowElapsedMs: Long): Long {
        val deadline = lockExpiresAtElapsedMs ?: return 0L
        return (deadline - nowElapsedMs).coerceAtLeast(0L)
    }

    fun pinCooldownRemainingMs(nowElapsedMs: Long): Long {
        val deadline = pinLockoutUntilElapsedMs ?: return 0L
        return (deadline - nowElapsedMs).coerceAtLeast(0L)
    }

    companion object {
        const val RECENT_ACTIVITY_COUNT: Int = 10

        fun from(
            vault: VaultData,
            vaultError: VaultError?,
            persistenceDegraded: Boolean,
            keySecurityLevel: KeySecurityLevel,
        ): LockUiState = LockUiState(
            isLoaded = true,
            lockState = vault.lockState,
            lockMode = vault.lockMode,
            lockExpiresAtElapsedMs = vault.lockExpiresAtElapsedMs,
            userName = vault.userName,
            pinSlots = vault.pinSlots.map { PinSlotSummary(it.id, it.label, it.createdAtEpochMs) },
            trustedFriendCount = vault.trustedFriends.size,
            trustedFriends = vault.trustedFriends.map {
                TrustedFriendSummary(
                    userId = it.userId,
                    name = it.name,
                    allowInstantLock = it.allowInstantLock,
                    pairedAtEpochMs = it.pairedAtEpochMs,
                    removalCooldownUntilElapsedMs = it.removalCooldownUntilElapsedMs,
                    removalCooldownRemainingMs = it.removalCooldownRemainingMs,
                )
            },
            pinFailedAttempts = vault.pinFailedAttempts,
            pinLockoutUntilElapsedMs = vault.pinLockoutUntilElapsedMs,
            recentActivity = vault.activityLog.take(RECENT_ACTIVITY_COUNT),
            vaultError = vaultError,
            persistenceDegraded = persistenceDegraded,
            keySecurityLevel = keySecurityLevel,
        )
    }
}
