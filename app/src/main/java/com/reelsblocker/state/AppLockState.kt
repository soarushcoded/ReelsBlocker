package com.reelsblocker.state

import com.reelsblocker.core.TimeAnchor
import com.reelsblocker.core.UNKNOWN_BOOT_COUNT
import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.data.model.LockMode
import com.reelsblocker.data.model.LockState
import com.reelsblocker.data.model.PinSlot
import com.reelsblocker.data.model.TrustedFriend
import com.reelsblocker.data.model.VaultData
import com.reelsblocker.security.PinManager
import com.reelsblocker.setup.PermissionStatus
import java.util.UUID

/** Result of a pure state-machine step. */
sealed interface Transition {
    data class Applied(val vault: VaultData) : Transition
    data class Rejected(val reason: RejectReason) : Transition
}

/**
 * The two-state machine (ONBOARDING -> ARMED_LOCKED <-> ARMED_UNLOCKED) as pure functions.
 *
 * No I/O, no clocks: every function receives the current [VaultData] and one [TimeAnchor]
 * reading and returns the next state. LockController is the only caller and handles
 * persistence. Nothing here can produce ONBOARDING from an armed state.
 */
object AppLockState {

    const val MIN_TIMED_LOCK_MINUTES: Int = 1
    const val MAX_TIMED_LOCK_MINUTES: Int = 168 * 60 + 59
    const val MAX_USER_NAME_LENGTH: Int = 40

    /** Release 2: paired-friend limits and the protected-removal delay. */
    const val MAX_TRUSTED_FRIENDS: Int = 8
    const val MAX_FRIEND_NAME_LENGTH: Int = 40
    const val FRIEND_REMOVAL_COOLDOWN_MS: Long = 24L * 60L * 60L * 1000L

    /** Allowed drift between a checkpoint and the live deadline before we assume a reboot. */
    private const val REBOOT_DETECTION_SLACK_MS: Long = 5_000L

    // ------------------------------------------------------------------ arming / locking

    fun arm(vault: VaultData, permissions: PermissionStatus, now: TimeAnchor): Transition = when {
        vault.lockState != LockState.ONBOARDING -> Transition.Rejected(RejectReason.ALREADY_ARMED)
        !permissions.allGranted -> Transition.Rejected(RejectReason.PERMISSIONS_MISSING)
        !vault.hasUnlockMethod -> Transition.Rejected(RejectReason.NO_PIN_CONFIGURED)
        else -> Transition.Applied(
            vault.copy(
                lockState = LockState.ARMED_UNLOCKED,
                lockMode = LockMode.NONE,
                lockRemainingMs = 0L,
                lockExpiresAtElapsedMs = null,
                anchorBootCount = now.bootCount,
            ).withLog("Blocker armed -> Unlocked", CommandSource.LOCAL_UI, now),
        )
    }

    fun lockManual(
        vault: VaultData,
        source: CommandSource,
        actorLabel: String,
        now: TimeAnchor,
    ): Transition = lockPrecheck(vault) ?: Transition.Applied(
        vault.copy(
            lockState = LockState.ARMED_LOCKED,
            lockMode = LockMode.MANUAL,
            lockRemainingMs = 0L,
            lockExpiresAtElapsedMs = null,
            anchorBootCount = now.bootCount,
        ).withLog("Locked until unlocked manually (${describe(source, actorLabel)})", source, now),
    )

    fun lockTimed(
        vault: VaultData,
        source: CommandSource,
        actorLabel: String,
        durationMinutes: Int,
        now: TimeAnchor,
    ): Transition {
        lockPrecheck(vault)?.let { return it }
        if (durationMinutes !in MIN_TIMED_LOCK_MINUTES..MAX_TIMED_LOCK_MINUTES) {
            return Transition.Rejected(RejectReason.INVALID_DURATION)
        }
        val durationMs = durationMinutes * 60_000L
        return Transition.Applied(
            vault.copy(
                lockState = LockState.ARMED_LOCKED,
                lockMode = LockMode.TIMED,
                lockRemainingMs = durationMs,
                lockExpiresAtElapsedMs = now.elapsedMs + durationMs,
                anchorBootCount = now.bootCount,
            ).withLog(
                "Locked for ${PinManager.formatDuration(durationMs)} (${describe(source, actorLabel)})",
                source,
                now,
            ),
        )
    }

    /** Locking needs NO PIN — only an armed+unlocked state and some way to unlock later. */
    private fun lockPrecheck(vault: VaultData): Transition.Rejected? = when {
        vault.lockState == LockState.ONBOARDING -> Transition.Rejected(RejectReason.NOT_ARMED)
        vault.lockState == LockState.ARMED_LOCKED -> Transition.Rejected(RejectReason.ALREADY_LOCKED)
        !vault.hasUnlockMethod -> Transition.Rejected(RejectReason.NO_UNLOCK_METHOD)
        else -> null
    }

    // ------------------------------------------------------------------ unlocking

    /**
     * ARMED_LOCKED -> ARMED_UNLOCKED. Clears any timer and the brute-force counters. Unlocked
     * has no timer: it stays unlocked until someone locks again.
     */
    fun unlock(
        vault: VaultData,
        source: CommandSource,
        actorLabel: String,
        now: TimeAnchor,
    ): Transition {
        if (vault.lockState != LockState.ARMED_LOCKED) {
            return Transition.Rejected(RejectReason.NOT_LOCKED)
        }
        val message = when (source) {
            CommandSource.FRIEND_PIN -> "Unlocked via PIN ($actorLabel)"
            CommandSource.TIMER -> "Timed lock expired -> Unlocked"
            CommandSource.BLE -> "Unlocked via BLE ($actorLabel)"
            CommandSource.LOCAL_UI, CommandSource.SYSTEM -> "Unlocked ($actorLabel)"
        }
        return Transition.Applied(
            PinManager.clearFailures(vault).copy(
                lockState = LockState.ARMED_UNLOCKED,
                lockMode = LockMode.NONE,
                lockRemainingMs = 0L,
                lockExpiresAtElapsedMs = null,
                anchorBootCount = now.bootCount,
            ).withLog(message, source, now),
        )
    }

    // ------------------------------------------------------------------ clock maintenance

    /**
     * Rebuilds elapsedRealtime deadlines after a reboot from the checkpointed remaining
     * durations. Reboot is detected by a changed BOOT_COUNT, or — if the boot count is
     * unavailable — by a deadline that lies further in the future than the last checkpoint
     * allows (elapsedRealtime restarted near zero).
     *
     * @return the re-anchored vault, or null if nothing needed to change.
     */
    fun reanchorIfRebooted(vault: VaultData, now: TimeAnchor): VaultData? {
        val bootKnown = now.bootCount != UNKNOWN_BOOT_COUNT
        val bootChanged = bootKnown &&
            vault.anchorBootCount != UNKNOWN_BOOT_COUNT &&
            vault.anchorBootCount != now.bootCount

        val lockDeadlineFromOldBoot = vault.lockExpiresAtElapsedMs?.let { deadline ->
            deadline - now.elapsedMs > vault.lockRemainingMs + REBOOT_DETECTION_SLACK_MS
        } ?: false
        val cooldownDeadlineFromOldBoot = vault.pinLockoutUntilElapsedMs?.let { deadline ->
            deadline - now.elapsedMs > vault.pinLockoutRemainingMs + REBOOT_DETECTION_SLACK_MS
        } ?: false

        val friendDeadlineFromOldBoot = vault.trustedFriends.any { friend ->
            friend.removalCooldownUntilElapsedMs?.let { deadline ->
                deadline - now.elapsedMs > friend.removalCooldownRemainingMs + REBOOT_DETECTION_SLACK_MS
            } ?: false
        }

        val rebooted = bootChanged || lockDeadlineFromOldBoot || cooldownDeadlineFromOldBoot ||
            friendDeadlineFromOldBoot

        if (!rebooted) {
            // First run with a readable boot count: just record the anchor.
            return if (bootKnown && vault.anchorBootCount == UNKNOWN_BOOT_COUNT) {
                vault.copy(anchorBootCount = now.bootCount)
            } else {
                null
            }
        }

        val timedLockActive = vault.lockState == LockState.ARMED_LOCKED &&
            vault.lockMode == LockMode.TIMED
        val newLockDeadline = if (timedLockActive) {
            now.elapsedMs + vault.lockRemainingMs.coerceAtLeast(0L)
        } else {
            null
        }
        val newCooldownDeadline = if (vault.pinLockoutRemainingMs > 0L) {
            now.elapsedMs + vault.pinLockoutRemainingMs
        } else {
            null
        }

        val reanchoredFriends = vault.trustedFriends.map { friend ->
            if (friend.isRemovalPending) {
                friend.copy(
                    removalCooldownUntilElapsedMs =
                        now.elapsedMs + friend.removalCooldownRemainingMs.coerceAtLeast(0L),
                )
            } else {
                friend
            }
        }

        var updated = vault.copy(
            lockExpiresAtElapsedMs = newLockDeadline,
            pinLockoutUntilElapsedMs = newCooldownDeadline,
            trustedFriends = reanchoredFriends,
            anchorBootCount = if (bootKnown) now.bootCount else vault.anchorBootCount,
        )
        if (timedLockActive) {
            updated = updated.withLog(
                "Device restarted -> timed lock resumed " +
                    "(${PinManager.formatDuration(vault.lockRemainingMs)} left)",
                CommandSource.SYSTEM,
                now,
            )
        }
        return updated
    }

    /**
     * Refreshes the checkpointed remaining durations from the live deadlines. A finished PIN
     * cooldown is cleared (the failure count is kept so the next wrong PIN escalates).
     *
     * @return the updated vault, or null if nothing changed.
     */
    fun checkpoint(vault: VaultData, now: TimeAnchor): VaultData? {
        var updated = vault

        val lockDeadline = vault.lockExpiresAtElapsedMs
        if (vault.lockState == LockState.ARMED_LOCKED &&
            vault.lockMode == LockMode.TIMED &&
            lockDeadline != null
        ) {
            val remaining = (lockDeadline - now.elapsedMs).coerceAtLeast(0L)
            if (remaining != vault.lockRemainingMs) {
                updated = updated.copy(lockRemainingMs = remaining)
            }
        }

        val cooldownDeadline = vault.pinLockoutUntilElapsedMs
        if (cooldownDeadline != null) {
            val remaining = (cooldownDeadline - now.elapsedMs).coerceAtLeast(0L)
            updated = if (remaining == 0L) {
                updated.copy(pinLockoutRemainingMs = 0L, pinLockoutUntilElapsedMs = null)
            } else if (remaining != vault.pinLockoutRemainingMs) {
                updated.copy(pinLockoutRemainingMs = remaining)
            } else {
                updated
            }
        }

        if (vault.trustedFriends.any { it.removalCooldownUntilElapsedMs != null }) {
            var friendsChanged = false
            val friends = vault.trustedFriends.map { friend ->
                val deadline = friend.removalCooldownUntilElapsedMs ?: return@map friend
                val remaining = (deadline - now.elapsedMs).coerceAtLeast(0L)
                if (remaining == friend.removalCooldownRemainingMs) {
                    friend
                } else {
                    friendsChanged = true
                    friend.copy(removalCooldownRemainingMs = remaining)
                }
            }
            if (friendsChanged) updated = updated.copy(trustedFriends = friends)
        }

        if (now.bootCount != UNKNOWN_BOOT_COUNT && updated.anchorBootCount != now.bootCount) {
            updated = updated.copy(anchorBootCount = now.bootCount)
        }

        return if (updated === vault) null else updated
    }

    /** Auto-unlocks a timed lock whose deadline has passed. Null if not due. */
    fun expireIfDue(vault: VaultData, now: TimeAnchor): VaultData? {
        val deadline = vault.lockExpiresAtElapsedMs ?: return null
        if (vault.lockState != LockState.ARMED_LOCKED || vault.lockMode != LockMode.TIMED) return null
        if (now.elapsedMs < deadline) return null
        return (unlock(vault, CommandSource.TIMER, "Timer", now) as? Transition.Applied)?.vault
    }

    /**
     * Removes friends whose 24 h removal cooldown has finished. A removal that would leave a
     * LOCKED phone with no way to unlock is held back until the phone is unlocked.
     *
     * @return the updated vault, or null if nothing was due.
     */
    fun completeDueFriendRemovals(vault: VaultData, now: TimeAnchor): VaultData? {
        var current = vault
        for (friend in vault.trustedFriends) {
            val deadline = friend.removalCooldownUntilElapsedMs ?: continue
            if (now.elapsedMs < deadline) continue
            if (current.lockState == LockState.ARMED_LOCKED && wouldLeaveNoUnlockMethod(current, friend.userId)) {
                continue
            }
            current = current.copy(trustedFriends = current.trustedFriends.filterNot { it.userId == friend.userId })
                .withLog("Friend removed after 24 h cooldown (${friend.name})", CommandSource.SYSTEM, now)
        }
        return if (current === vault) null else current
    }

    /** Applies reboot re-anchoring, checkpointing, expiry and due removals, in that order. */
    fun normalize(vault: VaultData, now: TimeAnchor): VaultData {
        var current = vault
        reanchorIfRebooted(current, now)?.let { current = it }
        checkpoint(current, now)?.let { current = it }
        expireIfDue(current, now)?.let { current = it }
        completeDueFriendRemovals(current, now)?.let { current = it }
        return current
    }

    // ------------------------------------------------------------------ trusted friends (v2)

    /** Pairing and per-friend settings are allowed only in ONBOARDING or ARMED_UNLOCKED. */
    fun canManageFriends(vault: VaultData): Boolean = vault.lockState != LockState.ARMED_LOCKED

    /**
     * Saves a friend after the owner confirmed the Safety Number. Re-pairing an existing friend
     * (same user ID) replaces the old secret and resets Allow Instant Lock to off.
     */
    fun addTrustedFriend(vault: VaultData, friend: TrustedFriend, now: TimeAnchor): Transition {
        if (!canManageFriends(vault)) return Transition.Rejected(RejectReason.FRIEND_MANAGEMENT_LOCKED)
        if (friend.userId.toString().equals(vault.userId, ignoreCase = true)) {
            return Transition.Rejected(RejectReason.CANNOT_PAIR_WITH_SELF)
        }
        val name = friend.name.trim()
        if (name.isEmpty() || name.length > MAX_FRIEND_NAME_LENGTH ||
            friend.sharedSecret.size != TrustedFriend.SHARED_SECRET_LENGTH
        ) {
            return Transition.Rejected(RejectReason.INVALID_FRIEND)
        }
        val cleaned = friend.copy(
            name = name,
            allowInstantLock = false,
            removalCooldownRemainingMs = 0L,
            removalCooldownUntilElapsedMs = null,
        )
        val existing = vault.trustedFriends.any { it.userId == friend.userId }
        if (!existing && vault.trustedFriends.size >= MAX_TRUSTED_FRIENDS) {
            return Transition.Rejected(RejectReason.FRIEND_LIMIT_REACHED)
        }
        val friends = if (existing) {
            vault.trustedFriends.map { if (it.userId == friend.userId) cleaned else it }
        } else {
            vault.trustedFriends + cleaned
        }
        val message = if (existing) "Friend re-paired ($name)" else "Friend paired via QR ($name)"
        return Transition.Applied(vault.copy(trustedFriends = friends).withLog(message, CommandSource.LOCAL_UI, now))
    }

    /**
     * Remove tapped. Unlocked (or onboarding): removed at once. Locked: starts a 24 h
     * monotonic cooldown, after which normalize() removes the friend. Refused while locked if
     * this friend is the last remaining way to unlock.
     */
    fun requestFriendRemoval(vault: VaultData, friendId: java.util.UUID, now: TimeAnchor): Transition {
        val friend = vault.trustedFriends.firstOrNull { it.userId == friendId }
            ?: return Transition.Rejected(RejectReason.FRIEND_NOT_FOUND)

        if (vault.lockState != LockState.ARMED_LOCKED) {
            return Transition.Applied(
                vault.copy(trustedFriends = vault.trustedFriends.filterNot { it.userId == friendId })
                    .withLog("Friend removed (${friend.name})", CommandSource.LOCAL_UI, now),
            )
        }
        if (friend.isRemovalPending) return Transition.Rejected(RejectReason.FRIEND_REMOVAL_PENDING)
        if (wouldLeaveNoUnlockMethod(vault, friendId)) {
            return Transition.Rejected(RejectReason.LAST_UNLOCK_METHOD)
        }
        val scheduled = friend.copy(
            removalCooldownRemainingMs = FRIEND_REMOVAL_COOLDOWN_MS,
            removalCooldownUntilElapsedMs = now.elapsedMs + FRIEND_REMOVAL_COOLDOWN_MS,
        )
        return Transition.Applied(
            vault.copy(
                trustedFriends = vault.trustedFriends.map { if (it.userId == friendId) scheduled else it },
                anchorBootCount = now.bootCount,
            ).withLog("Removal of ${friend.name} scheduled (24 h cooldown)", CommandSource.LOCAL_UI, now),
        )
    }

    /** Cancels a pending removal. Always allowed: it only keeps an unlock method. */
    fun cancelFriendRemoval(vault: VaultData, friendId: java.util.UUID, now: TimeAnchor): Transition {
        val friend = vault.trustedFriends.firstOrNull { it.userId == friendId }
            ?: return Transition.Rejected(RejectReason.FRIEND_NOT_FOUND)
        if (!friend.isRemovalPending) return Transition.Applied(vault)
        val restored = friend.copy(removalCooldownRemainingMs = 0L, removalCooldownUntilElapsedMs = null)
        return Transition.Applied(
            vault.copy(trustedFriends = vault.trustedFriends.map { if (it.userId == friendId) restored else it })
                .withLog("Removal of ${friend.name} cancelled", CommandSource.LOCAL_UI, now),
        )
    }

    /** Allow Instant Lock may only change while not locked. Defaults to off. */
    fun setFriendAllowInstantLock(
        vault: VaultData,
        friendId: java.util.UUID,
        allow: Boolean,
        now: TimeAnchor,
    ): Transition {
        if (!canManageFriends(vault)) return Transition.Rejected(RejectReason.FRIEND_MANAGEMENT_LOCKED)
        val friend = vault.trustedFriends.firstOrNull { it.userId == friendId }
            ?: return Transition.Rejected(RejectReason.FRIEND_NOT_FOUND)
        if (friend.allowInstantLock == allow) return Transition.Applied(vault)
        val updated = friend.copy(allowInstantLock = allow)
        val message = if (allow) {
            "Instant Lock allowed for ${friend.name}"
        } else {
            "Instant Lock turned off for ${friend.name}"
        }
        return Transition.Applied(
            vault.copy(trustedFriends = vault.trustedFriends.map { if (it.userId == friendId) updated else it })
                .withLog(message, CommandSource.LOCAL_UI, now),
        )
    }

    /**
     * True if removing [friendId] would leave no Friend PIN and no other friend that is not
     * itself on its way out.
     */
    private fun wouldLeaveNoUnlockMethod(vault: VaultData, friendId: java.util.UUID): Boolean =
        vault.pinSlots.isEmpty() &&
            vault.trustedFriends.none { it.userId != friendId && !it.isRemovalPending }

    // ------------------------------------------------------------------ PIN slot management

    /** Slot changes are allowed only in ONBOARDING or ARMED_UNLOCKED — never while locked. */
    fun canManageSlots(vault: VaultData): Boolean = vault.lockState != LockState.ARMED_LOCKED

    /** Validates a friend label; returns the normalized label or a rejection. */
    fun validateLabel(
        vault: VaultData,
        rawLabel: String,
        ignoreSlotId: UUID? = null,
    ): Pair<String?, RejectReason?> {
        val label = rawLabel.trim()
        if (label.isEmpty() || label.length > PinManager.MAX_LABEL_LENGTH) {
            return null to RejectReason.INVALID_LABEL
        }
        val duplicate = vault.pinSlots.any { slot ->
            slot.id != ignoreSlotId && slot.label.equals(label, ignoreCase = true)
        }
        if (duplicate) return null to RejectReason.DUPLICATE_LABEL
        return label to null
    }

    /** Fast pre-check before spending ~100+ ms on PBKDF2. */
    fun precheckAddSlot(vault: VaultData, rawLabel: String): RejectReason? = when {
        !canManageSlots(vault) -> RejectReason.SLOT_MANAGEMENT_LOCKED
        vault.pinSlots.size >= PinManager.MAX_SLOTS -> RejectReason.SLOT_LIMIT_REACHED
        else -> validateLabel(vault, rawLabel).second
    }

    fun addPinSlot(vault: VaultData, slot: PinSlot, now: TimeAnchor): Transition {
        precheckAddSlot(vault, slot.label)?.let { return Transition.Rejected(it) }
        return Transition.Applied(
            vault.copy(pinSlots = vault.pinSlots + slot)
                .withLog("Friend PIN added (${slot.label})", CommandSource.LOCAL_UI, now),
        )
    }

    fun replacePinSlot(vault: VaultData, rehashed: PinSlot, now: TimeAnchor): Transition {
        if (!canManageSlots(vault)) return Transition.Rejected(RejectReason.SLOT_MANAGEMENT_LOCKED)
        if (vault.pinSlots.none { it.id == rehashed.id }) {
            return Transition.Rejected(RejectReason.SLOT_NOT_FOUND)
        }
        return Transition.Applied(
            vault.copy(pinSlots = vault.pinSlots.map { if (it.id == rehashed.id) rehashed else it })
                .withLog("Friend PIN changed (${rehashed.label})", CommandSource.LOCAL_UI, now),
        )
    }

    fun removePinSlot(vault: VaultData, slotId: UUID, now: TimeAnchor): Transition {
        if (!canManageSlots(vault)) return Transition.Rejected(RejectReason.SLOT_MANAGEMENT_LOCKED)
        val slot = vault.pinSlots.firstOrNull { it.id == slotId }
            ?: return Transition.Rejected(RejectReason.SLOT_NOT_FOUND)
        return Transition.Applied(
            vault.copy(pinSlots = vault.pinSlots.filterNot { it.id == slotId })
                .withLog("Friend PIN removed (${slot.label})", CommandSource.LOCAL_UI, now),
        )
    }

    fun setUserName(vault: VaultData, rawName: String): Transition {
        val name = rawName.trim()
        if (name.length > MAX_USER_NAME_LENGTH) {
            return Transition.Rejected(RejectReason.INVALID_USER_NAME)
        }
        return Transition.Applied(vault.copy(userName = name))
    }

    private fun describe(source: CommandSource, actorLabel: String): String = when (source) {
        CommandSource.LOCAL_UI -> "from this phone"
        CommandSource.BLE -> "by $actorLabel via BLE"
        CommandSource.FRIEND_PIN -> "by $actorLabel"
        CommandSource.TIMER, CommandSource.SYSTEM -> actorLabel
    }
}
