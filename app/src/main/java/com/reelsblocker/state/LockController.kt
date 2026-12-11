package com.reelsblocker.state

import android.content.Context
import com.reelsblocker.core.AndroidMonotonicClock
import com.reelsblocker.core.MonotonicClock
import com.reelsblocker.core.SafeLog
import com.reelsblocker.core.TimeAnchor
import com.reelsblocker.core.UNKNOWN_BOOT_COUNT
import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.data.model.LockMode
import com.reelsblocker.data.model.LockState
import com.reelsblocker.data.model.TrustedFriend
import com.reelsblocker.data.model.VaultData
import com.reelsblocker.data.vault.EncryptedVault
import com.reelsblocker.data.vault.KeySecurityLevel
import com.reelsblocker.data.vault.KeystoreCipher
import com.reelsblocker.data.vault.VaultError
import com.reelsblocker.data.vault.VaultLoadResult
import com.reelsblocker.security.PinManager
import com.reelsblocker.security.wipe
import com.reelsblocker.setup.PermissionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide owner of the lock state. The ONLY component that reads or writes the vault.
 *
 * Concurrency: every read-modify-write runs under [vaultMutex], so state transitions are
 * serialized and each one is persisted atomically before it becomes visible. PIN attempts are
 * additionally serialized by [pinAttemptMutex] so parallel guesses cannot race the cooldown.
 *
 * Fail-closed: if an existing vault fails authentication, the controller exposes
 * ARMED_LOCKED (MANUAL) with [LockUiState.vaultError] set, refuses every mutation, and never
 * overwrites the original ciphertext.
 */
class LockController private constructor(
    private val encryptedVault: EncryptedVault,
    private val cipher: KeystoreCipher,
    private val pinManager: PinManager,
    private val clock: MonotonicClock,
    private val scope: CoroutineScope,
) {

    private val vaultMutex = Mutex()
    private val pinAttemptMutex = Mutex()

    @Volatile
    private var current: VaultData? = null

    @Volatile
    private var vaultError: VaultError? = null

    @Volatile
    private var persistenceDegraded: Boolean = false

    @Volatile
    private var keySecurityLevel: KeySecurityLevel = KeySecurityLevel.UNKNOWN

    private var tickerJob: Job? = null

    /** Coalesces background normalize requests from the per-event fast path. */
    private val normalizeScheduled = AtomicBoolean(false)

    private val _state = MutableStateFlow(LockUiState())
    val state: StateFlow<LockUiState> = _state.asStateFlow()

    // ================================================================== lifecycle

    /** Loads the vault (idempotent). Called from Application.onCreate and boot. */
    suspend fun initialize() {
        vaultMutex.withLock { loadIfNeededLocked() }
    }

    /** BOOT_COMPLETED: re-anchor timed lock + PIN cooldown to the new boot's clock. */
    suspend fun onBootCompleted() {
        checkpointNow()
    }

    /** ACTION_SHUTDOWN: persist exact remaining durations before power-off. */
    suspend fun onShutdown() {
        checkpointNow()
    }

    /**
     * Persists remaining timed-lock / cooldown durations (also re-anchors after reboot and
     * applies expiry). The accessibility service calls this every 60 s while locked.
     */
    suspend fun checkpointNow() {
        mutate { vault, _ -> Transition.Applied(vault) }
    }

    // ================================================================== fast read path

    /**
     * Synchronous, allocation-light check for the accessibility service on every event.
     *
     * Returns true (block) while ARMED_LOCKED. Before the vault has loaded it returns true
     * (fail-closed). If a timed lock has just expired it returns false and schedules the
     * persisted unlock in the background.
     */
    fun isBlockingActive(): Boolean {
        if (vaultError != null) return true
        val vault = current ?: return true
        if (vault.lockState != LockState.ARMED_LOCKED) return false
        if (vault.lockMode != LockMode.TIMED) return true

        val deadline = vault.lockExpiresAtElapsedMs ?: return true
        val bootCount = clock.bootCount()
        val sameBoot = bootCount == vault.anchorBootCount || bootCount == UNKNOWN_BOOT_COUNT
        if (!sameBoot) {
            // Deadline belongs to a previous boot: stay locked and re-anchor in background.
            scheduleNormalize()
            return true
        }
        if (clock.elapsedRealtimeMs() < deadline) return true
        scheduleNormalize()
        return false
    }

    private fun scheduleNormalize() {
        if (!normalizeScheduled.compareAndSet(false, true)) return
        scope.launch {
            try {
                checkpointNow()
            } finally {
                normalizeScheduled.set(false)
            }
        }
    }

    /** True while ONBOARDING is over (anti-tamper is armed only while locked; see Phase 2). */
    fun isArmed(): Boolean = (current?.lockState ?: LockState.ARMED_LOCKED) != LockState.ONBOARDING

    /** Lazy expiry check: cheap no-op unless a timed lock is actually due. */
    suspend fun checkTimedExpiry() {
        val vault = current ?: return
        if (vault.lockState != LockState.ARMED_LOCKED || vault.lockMode != LockMode.TIMED) return
        val deadline = vault.lockExpiresAtElapsedMs ?: return
        if (clock.elapsedRealtimeMs() < deadline && clock.bootCount() == vault.anchorBootCount) return
        checkpointNow()
    }

    // ================================================================== commands

    /**
     * The v1/v2 command seam. [LockCommand.Unlock] is accepted only from
     * [CommandSource.BLE] (Release 2, after mutual authentication); local unlocks must use
     * [unlockWithPin].
     */
    suspend fun dispatch(command: LockCommand): CommandResult = when (command) {
        is LockCommand.Unlock -> {
            if (command.source != CommandSource.BLE) {
                CommandResult.Rejected(RejectReason.SOURCE_NOT_ALLOWED)
            } else {
                mutate { vault, now ->
                    AppLockState.unlock(vault, command.source, command.actorLabel, now)
                }.toCommandResult()
            }
        }

        is LockCommand.LockManual -> mutate { vault, now ->
            AppLockState.lockManual(vault, command.source, command.actorLabel, now)
        }.toCommandResult()

        is LockCommand.LockTimed -> mutate { vault, now ->
            AppLockState.lockTimed(
                vault,
                command.source,
                command.actorLabel,
                command.durationMinutes,
                now,
            )
        }.toCommandResult()
    }

    /** ONBOARDING -> ARMED_UNLOCKED once every permission is granted and >= 1 PIN exists. */
    suspend fun arm(permissions: PermissionStatus): CommandResult =
        mutate { vault, now -> AppLockState.arm(vault, permissions, now) }.toCommandResult()

    suspend fun setUserName(name: String): CommandResult =
        mutate { vault, _ -> AppLockState.setUserName(vault, name) }.toCommandResult()

    /**
     * Verifies [pin] against every Friend PIN slot and unlocks on a match.
     * Takes ownership of [pin] and wipes it before returning.
     */
    suspend fun unlockWithPin(pin: CharArray): PinUnlockResult {
        try {
            return pinAttemptMutex.withLock {
                val snapshot = vaultMutex.withLock {
                    loadIfNeededLocked()
                    normalizeAndCommitLocked()
                    current
                }
                if (vaultError != null || snapshot == null) {
                    return PinUnlockResult.Failed(RejectReason.VAULT_UNAVAILABLE)
                }
                if (snapshot.lockState != LockState.ARMED_LOCKED) return PinUnlockResult.NotLocked

                val cooldown = PinManager.lockoutRemainingMs(snapshot, clock.anchor())
                if (cooldown > 0L) return PinUnlockResult.CoolingDown(cooldown)

                if (!pinManager.isValidPinFormat(pin)) return PinUnlockResult.InvalidFormat

                val matched = pinManager.findMatchingSlot(pin, snapshot.pinSlots)

                var outcome: PinUnlockResult = PinUnlockResult.NotLocked
                val transition = mutate { vault, now ->
                    when {
                        vault.lockState != LockState.ARMED_LOCKED -> {
                            outcome = PinUnlockResult.NotLocked
                            Transition.Rejected(RejectReason.NOT_LOCKED)
                        }

                        matched != null && vault.pinSlots.any { it.id == matched.id } -> {
                            outcome = PinUnlockResult.Unlocked(matched.label)
                            AppLockState.unlock(vault, CommandSource.FRIEND_PIN, matched.label, now)
                        }

                        else -> {
                            val failed = PinManager.applyFailedAttempt(vault, now)
                            val cooldownMs = failed.pinLockoutRemainingMs
                            outcome = PinUnlockResult.WrongPin(
                                failedAttempts = failed.pinFailedAttempts,
                                attemptsBeforeCooldown = if (cooldownMs > 0L) {
                                    0
                                } else {
                                    (PinManager.FREE_ATTEMPTS - failed.pinFailedAttempts)
                                        .coerceAtLeast(0)
                                },
                                cooldownMs = cooldownMs,
                            )
                            Transition.Applied(failed)
                        }
                    }
                }
                if (transition is Transition.Rejected &&
                    transition.reason != RejectReason.NOT_LOCKED
                ) {
                    return PinUnlockResult.Failed(transition.reason)
                }
                outcome
            }
        } finally {
            pin.wipe()
        }
    }

    /** Adds a Friend PIN (max 5). Only in ONBOARDING / ARMED_UNLOCKED. Wipes [pin]. */
    suspend fun addPinSlot(label: String, pin: CharArray): CommandResult {
        try {
            val snapshot = loadedSnapshot() ?: return CommandResult.Rejected(RejectReason.VAULT_UNAVAILABLE)
            AppLockState.precheckAddSlot(snapshot, label)?.let { return CommandResult.Rejected(it) }
            if (!pinManager.isValidPinFormat(pin)) {
                return CommandResult.Rejected(RejectReason.INVALID_PIN_FORMAT)
            }
            val normalizedLabel = label.trim()
            val slot = pinManager.createSlot(normalizedLabel, pin, clock.wallClockMs())
            return mutate { vault, now -> AppLockState.addPinSlot(vault, slot, now) }.toCommandResult()
        } finally {
            pin.wipe()
        }
    }

    /** Replaces a Friend PIN (new salt + hash). Only in ONBOARDING / ARMED_UNLOCKED. Wipes [pin]. */
    suspend fun changePin(slotId: UUID, newPin: CharArray): CommandResult {
        try {
            val snapshot = loadedSnapshot() ?: return CommandResult.Rejected(RejectReason.VAULT_UNAVAILABLE)
            if (!AppLockState.canManageSlots(snapshot)) {
                return CommandResult.Rejected(RejectReason.SLOT_MANAGEMENT_LOCKED)
            }
            val existing = snapshot.pinSlots.firstOrNull { it.id == slotId }
                ?: return CommandResult.Rejected(RejectReason.SLOT_NOT_FOUND)
            if (!pinManager.isValidPinFormat(newPin)) {
                return CommandResult.Rejected(RejectReason.INVALID_PIN_FORMAT)
            }
            val rehashed = pinManager.rehash(existing, newPin)
            return mutate { vault, now -> AppLockState.replacePinSlot(vault, rehashed, now) }
                .toCommandResult()
        } finally {
            newPin.wipe()
        }
    }

    /** Appends a non-sensitive event to the encrypted activity log (e.g. device admin changes). */
    suspend fun recordEvent(message: String, source: CommandSource) {
        mutate { vault, now -> Transition.Applied(vault.withLog(message, source, now)) }
    }

    // ================================================================== trusted friends (v2)

    /**
     * Persists a friend after the owner confirmed the 6-digit Safety Number. Only in
     * ONBOARDING / ARMED_UNLOCKED (pairing while locked would be an unlock bypass).
     */
    suspend fun addTrustedFriend(friend: TrustedFriend): CommandResult =
        mutate { vault, now -> AppLockState.addTrustedFriend(vault, friend, now) }.toCommandResult()

    /** Remove: immediate while unlocked; starts the 24 h protected cooldown while locked. */
    suspend fun requestFriendRemoval(friendId: UUID): CommandResult =
        mutate { vault, now -> AppLockState.requestFriendRemoval(vault, friendId, now) }.toCommandResult()

    suspend fun cancelFriendRemoval(friendId: UUID): CommandResult =
        mutate { vault, now -> AppLockState.cancelFriendRemoval(vault, friendId, now) }.toCommandResult()

    /** Allow Instant Lock (BLE lock commands skip the approval prompt). Only while not locked. */
    suspend fun setAllowInstantLock(friendId: UUID, allow: Boolean): CommandResult =
        mutate { vault, now -> AppLockState.setFriendAllowInstantLock(vault, friendId, allow, now) }
            .toCommandResult()

    /**
     * This phone's identity for QR pairing and BLE (null while the vault is unavailable).
     */
    suspend fun localIdentity(): LocalIdentity? = vaultMutex.withLock {
        loadIfNeededLocked()
        if (vaultError != null) return@withLock null
        val vault = current ?: return@withLock null
        val id = try {
            UUID.fromString(vault.userId)
        } catch (e: IllegalArgumentException) {
            return@withLock null
        }
        LocalIdentity(userId = id, name = vault.userName)
    }

    /**
     * Paired friends WITH their shared secrets, for the in-process BLE engine only.
     * Returns defensive copies; callers must not log or persist them.
     */
    internal suspend fun trustedFriendsForBle(): List<TrustedFriend> = vaultMutex.withLock {
        loadIfNeededLocked()
        if (vaultError != null) return@withLock emptyList()
        current?.trustedFriends?.map { it.copy(sharedSecret = it.sharedSecret.copyOf()) }.orEmpty()
    }

    /** Removes a Friend PIN. Only in ONBOARDING / ARMED_UNLOCKED. */
    suspend fun removePinSlot(slotId: UUID): CommandResult =
        mutate { vault, now -> AppLockState.removePinSlot(vault, slotId, now) }.toCommandResult()

    // ================================================================== internals

    private suspend fun loadedSnapshot(): VaultData? = vaultMutex.withLock {
        loadIfNeededLocked()
        if (vaultError != null) null else current
    }

    /**
     * Normalizes (reboot re-anchor, checkpoint, expiry), applies [block], and commits the
     * result atomically. Runs entirely under [vaultMutex].
     */
    private suspend fun mutate(block: (VaultData, TimeAnchor) -> Transition): Transition =
        vaultMutex.withLock {
            loadIfNeededLocked()
            if (vaultError != null) return@withLock Transition.Rejected(RejectReason.VAULT_UNAVAILABLE)
            val base = current ?: return@withLock Transition.Rejected(RejectReason.VAULT_UNAVAILABLE)

            val now = clock.anchor()
            val normalized = AppLockState.normalize(base, now)
            when (val result = block(normalized, now)) {
                is Transition.Applied -> {
                    val target = AppLockState.checkpoint(result.vault, now) ?: result.vault
                    if (commitLocked(base, target)) {
                        Transition.Applied(target)
                    } else {
                        Transition.Rejected(RejectReason.STORAGE_FAILURE)
                    }
                }

                is Transition.Rejected -> {
                    if (normalized !== base) commitLocked(base, normalized)
                    result
                }
            }
        }

    private suspend fun normalizeAndCommitLocked() {
        if (vaultError != null) return
        val base = current ?: return
        val normalized = AppLockState.normalize(base, clock.anchor())
        if (normalized !== base) commitLocked(base, normalized)
    }

    /**
     * Persists [target], then publishes it. If persisting fails, a change that ends in
     * ARMED_LOCKED is still applied in memory (fail-closed: blocking continues), while any
     * change that would relax protection is discarded.
     */
    private suspend fun commitLocked(base: VaultData, target: VaultData): Boolean {
        if (target == base) {
            publishLocked(target)
            return true
        }
        return try {
            encryptedVault.save(target)
            persistenceDegraded = false
            current = target
            publishLocked(target)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLog.w("Vault save failed", e)
            persistenceDegraded = true
            if (target.lockState == LockState.ARMED_LOCKED) {
                current = target
                publishLocked(target)
                true
            } else {
                publishLocked(base)
                false
            }
        }
    }

    private suspend fun loadIfNeededLocked() {
        if (current != null) return
        val now = clock.anchor()
        when (val result = encryptedVault.load()) {
            is VaultLoadResult.Empty -> {
                val fresh = VaultData.fresh(userId = UUID.randomUUID().toString(), at = now)
                try {
                    encryptedVault.save(fresh)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SafeLog.w("Initial vault save failed", e)
                    persistenceDegraded = true
                }
                current = fresh
            }

            is VaultLoadResult.Loaded -> {
                current = result.data
                val normalized = AppLockState.normalize(result.data, now)
                if (normalized !== result.data) {
                    try {
                        encryptedVault.save(normalized)
                        current = normalized
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        SafeLog.w("Vault normalize save failed", e)
                        persistenceDegraded = true
                        if (normalized.lockState == LockState.ARMED_LOCKED) current = normalized
                    }
                }
            }

            is VaultLoadResult.Corrupted -> {
                vaultError = result.error
                current = VaultData.failClosed(now)
            }
        }
        keySecurityLevel = cipher.keySecurityLevel()
        current?.let { publishLocked(it) }
    }

    private fun publishLocked(vault: VaultData) {
        _state.value = LockUiState.from(vault, vaultError, persistenceDegraded, keySecurityLevel)
        updateTickerLocked(vault)
    }

    /**
     * Lightweight in-process ticker: runs only while a timed lock or a PIN cooldown is active,
     * wakes at the deadline or every 60 s, checkpoints, and auto-unlocks on expiry. (The
     * accessibility service also checks lazily on every event, since coroutine delays do not
     * advance during deep sleep.)
     */
    private fun updateTickerLocked(vault: VaultData) {
        val needsTicker = vaultError == null && (
            (vault.lockState == LockState.ARMED_LOCKED && vault.lockMode == LockMode.TIMED) ||
                vault.pinLockoutUntilElapsedMs != null ||
                vault.trustedFriends.any { it.removalCooldownUntilElapsedMs != null }
            )
        if (needsTicker) {
            if (tickerJob?.isActive != true) tickerJob = scope.launch { runTicker() }
        } else {
            tickerJob?.cancel()
            tickerJob = null
        }
    }

    private suspend fun runTicker() {
        while (currentCoroutineContext().isActive) {
            val vault = current ?: return
            val now = clock.elapsedRealtimeMs()
            val untilLock = vault.lockExpiresAtElapsedMs?.let { it - now } ?: Long.MAX_VALUE
            val untilCooldown = vault.pinLockoutUntilElapsedMs?.let { it - now } ?: Long.MAX_VALUE
            // Only future friend-removal deadlines shorten the wait: a removal held back
            // (locked + last unlock method) must not make the ticker spin.
            val untilFriendRemoval = vault.trustedFriends
                .mapNotNull { friend -> friend.removalCooldownUntilElapsedMs?.let { it - now } }
                .filter { it > 0L }
                .minOrNull() ?: Long.MAX_VALUE
            val wait = minOf(untilLock, untilCooldown, untilFriendRemoval, CHECKPOINT_INTERVAL_MS)
                .coerceAtLeast(MIN_TICK_MS)
            delay(wait)
            checkpointNow()
        }
    }

    private fun Transition.toCommandResult(): CommandResult = when (this) {
        is Transition.Applied -> CommandResult.Success
        is Transition.Rejected -> CommandResult.Rejected(reason)
    }

    companion object {
        const val CHECKPOINT_INTERVAL_MS: Long = 60_000L
        private const val MIN_TICK_MS: Long = 250L

        @Volatile
        private var instance: LockController? = null

        fun getInstance(context: Context): LockController =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }

        private fun create(app: Context): LockController {
            val cipher = KeystoreCipher(app.packageName)
            return LockController(
                encryptedVault = EncryptedVault(app, cipher),
                cipher = cipher,
                pinManager = PinManager(),
                clock = AndroidMonotonicClock(app),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            )
        }
    }
}

/** This phone's pairing identity: shown in our QR code and used in BLE authentication. */
data class LocalIdentity(
    val userId: UUID,
    val name: String,
)
