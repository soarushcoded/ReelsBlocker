package com.reelsblocker.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.reelsblocker.admin.ReelsDeviceAdminReceiver
import com.reelsblocker.ble.BleApprovalGate
import com.reelsblocker.ble.BleCommand
import com.reelsblocker.ble.BleCommandType
import com.reelsblocker.ble.BleSyncForegroundService
import com.reelsblocker.ble.BleSyncStatus
import com.reelsblocker.ble.BleSyncUiState
import com.reelsblocker.ble.PendingBleCommand
import com.reelsblocker.ble.describeBleCommand
import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.security.PinManager
import com.reelsblocker.setup.PermissionStatus
import com.reelsblocker.setup.SetupPermissionChecker
import com.reelsblocker.state.AppLockState
import com.reelsblocker.state.CommandResult
import com.reelsblocker.state.LockCommand
import com.reelsblocker.state.LockController
import com.reelsblocker.state.LockUiState
import com.reelsblocker.state.PinUnlockResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Holds every piece of dashboard UI state (open dialog, keypad progress, lock-option inputs)
 * so rotation and multi-window resizing never lose input. PIN digits live only in [PinBuffer]s
 * and are wiped on submit, dialog change and onCleared().
 */
class DashboardViewModel(application: Application) : AndroidViewModel(application) {

    private val controller = LockController.getInstance(application)

    val lockState: StateFlow<LockUiState> = controller.state

    private val _permissions = MutableStateFlow(SetupPermissionChecker.check(application))
    val permissions: StateFlow<PermissionStatus> = _permissions.asStateFlow()

    private val _dialog = MutableStateFlow<DashboardDialog>(DashboardDialog.None)
    val dialog: StateFlow<DashboardDialog> = _dialog.asStateFlow()

    private val _pinEntry = MutableStateFlow(PinEntryUi())
    val pinEntry: StateFlow<PinEntryUi> = _pinEntry.asStateFlow()

    private val _lockOptions = MutableStateFlow(LockOptionsUi())
    val lockOptions: StateFlow<LockOptionsUi> = _lockOptions.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** v2: BLE service status and the owner-approval request waiting for a decision. */
    val bleStatus: StateFlow<BleSyncUiState> = BleSyncStatus.state
    val pendingApproval: StateFlow<PendingBleCommand?> = BleApprovalGate.pending

    private val _screen = MutableStateFlow(AppScreen.DASHBOARD)
    val screen: StateFlow<AppScreen> = _screen.asStateFlow()

    /** Increments on every Add Friend, so each pairing gets a fresh ViewModel and key pair. */
    private val _pairingSession = MutableStateFlow(0)
    val pairingSession: StateFlow<Int> = _pairingSession.asStateFlow()

    private val firstEntry = PinBuffer()
    private val confirmEntry = PinBuffer()

    init {
        viewModelScope.launch { controller.initialize() }
    }

    // ================================================================== general

    fun refreshPermissions() {
        _permissions.value = SetupPermissionChecker.check(getApplication())
    }

    fun messageShown() {
        _message.value = null
    }

    fun showMessage(text: String) {
        _message.value = text
    }

    fun openDialog(dialog: DashboardDialog) {
        resetPinEntry()
        if (dialog == DashboardDialog.LockOptions || dialog is DashboardDialog.FriendLockOptions) {
            _lockOptions.value = LockOptionsUi()
        }
        _dialog.value = dialog
    }

    fun dismissDialog() {
        if (_pinEntry.value.busy || _lockOptions.value.busy) return
        resetPinEntry()
        _dialog.value = DashboardDialog.None
    }

    private fun closeDialog() {
        resetPinEntry()
        _dialog.value = DashboardDialog.None
    }

    private fun resetPinEntry() {
        firstEntry.wipe()
        confirmEntry.wipe()
        _pinEntry.value = PinEntryUi()
    }

    // ================================================================== keypad

    fun setPinLabel(label: String) {
        _pinEntry.update { it.copy(label = label.take(PinManager.MAX_LABEL_LENGTH), error = null) }
    }

    fun onDigit(digit: Char) {
        if (_pinEntry.value.busy) return
        val buffer = activeBuffer()
        if (buffer.append(digit)) {
            _pinEntry.update { it.copy(length = buffer.length, error = null) }
        }
    }

    fun onBackspace() {
        if (_pinEntry.value.busy) return
        val buffer = activeBuffer()
        buffer.backspace()
        _pinEntry.update { it.copy(length = buffer.length, error = null) }
    }

    private fun activeBuffer(): PinBuffer =
        if (_pinEntry.value.stage == PinStage.CONFIRM) confirmEntry else firstEntry

    fun onPinSubmit() {
        if (_pinEntry.value.busy) return
        when (val dialog = _dialog.value) {
            DashboardDialog.UnlockPin -> submitUnlock()
            DashboardDialog.AddPin -> submitNewPin(slotIdToChange = null, label = _pinEntry.value.label)
            is DashboardDialog.ChangePin -> submitNewPin(slotIdToChange = dialog.slotId, label = dialog.label)
            else -> Unit
        }
    }

    private fun submitUnlock() {
        if (firstEntry.length < PinManager.MIN_PIN_LENGTH) {
            _pinEntry.update { it.copy(error = "Enter 6–12 digits.") }
            return
        }
        val pin = firstEntry.copyOut()
        firstEntry.wipe()
        _pinEntry.update { it.copy(length = 0, busy = true, error = null) }
        viewModelScope.launch {
            when (val result = controller.unlockWithPin(pin)) {
                is PinUnlockResult.Unlocked -> {
                    closeDialog()
                    _message.value = "Unlocked by ${result.friendLabel}"
                }

                is PinUnlockResult.WrongPin -> {
                    val error = if (result.cooldownMs > 0L) {
                        "Wrong PIN. PIN entry paused for ${formatDurationShort(result.cooldownMs)}."
                    } else {
                        "Wrong PIN. ${result.attemptsBeforeCooldown} attempt(s) left before a cooldown."
                    }
                    _pinEntry.update { it.copy(busy = false, error = error) }
                }

                is PinUnlockResult.CoolingDown -> _pinEntry.update {
                    it.copy(
                        busy = false,
                        error = "Too many wrong PINs. Try again in ${formatCountdown(result.remainingMs)}.",
                    )
                }

                PinUnlockResult.NotLocked -> {
                    closeDialog()
                    _message.value = "Already unlocked."
                }

                PinUnlockResult.InvalidFormat -> _pinEntry.update {
                    it.copy(busy = false, error = "PIN must be 6–12 digits.")
                }

                is PinUnlockResult.Failed -> _pinEntry.update {
                    it.copy(busy = false, error = result.reason.userMessage)
                }
            }
        }
    }

    private fun submitNewPin(slotIdToChange: java.util.UUID?, label: String) {
        val entry = _pinEntry.value
        if (slotIdToChange == null && label.isBlank()) {
            _pinEntry.update { it.copy(error = "Enter your friend's name first.") }
            return
        }
        when (entry.stage) {
            PinStage.ENTER -> {
                if (firstEntry.length < PinManager.MIN_PIN_LENGTH) {
                    _pinEntry.update { it.copy(error = "PIN must be 6–12 digits.") }
                    return
                }
                _pinEntry.update { it.copy(stage = PinStage.CONFIRM, length = 0, error = null) }
            }

            PinStage.CONFIRM -> {
                if (!firstEntry.sameDigitsAs(confirmEntry)) {
                    firstEntry.wipe()
                    confirmEntry.wipe()
                    _pinEntry.update {
                        it.copy(stage = PinStage.ENTER, length = 0, error = "PINs didn't match. Start again.")
                    }
                    return
                }
                val pin = firstEntry.copyOut()
                firstEntry.wipe()
                confirmEntry.wipe()
                _pinEntry.update { it.copy(length = 0, busy = true, error = null) }
                viewModelScope.launch {
                    val result = if (slotIdToChange == null) {
                        controller.addPinSlot(label, pin)
                    } else {
                        controller.changePin(slotIdToChange, pin)
                    }
                    when (result) {
                        CommandResult.Success -> {
                            closeDialog()
                            _message.value = if (slotIdToChange == null) {
                                "Friend PIN added for ${label.trim()}"
                            } else {
                                "PIN changed for $label"
                            }
                        }

                        is CommandResult.Rejected -> _pinEntry.update {
                            it.copy(stage = PinStage.ENTER, busy = false, error = result.reason.userMessage)
                        }
                    }
                }
            }
        }
    }

    // ================================================================== locking

    fun selectLockChoice(choice: LockChoice) {
        _lockOptions.update { it.copy(choice = choice, error = null) }
    }

    fun setLockHours(value: String) {
        _lockOptions.update {
            it.copy(hours = value.filter(Char::isDigit).take(3), choice = LockChoice.TIMED, error = null)
        }
    }

    fun setLockMinutes(value: String) {
        _lockOptions.update {
            it.copy(minutes = value.filter(Char::isDigit).take(2), choice = LockChoice.TIMED, error = null)
        }
    }

    fun applyQuickDuration(totalMinutes: Int) {
        _lockOptions.update {
            it.copy(
                choice = LockChoice.TIMED,
                hours = (totalMinutes / 60).toString(),
                minutes = (totalMinutes % 60).toString(),
                error = null,
            )
        }
    }

    /**
     * Validates the Lock Options inputs. Returns the timed-lock minutes (0 for Manual), or null
     * after showing an error.
     */
    private fun validatedLockMinutes(): Int? {
        val options = _lockOptions.value
        if (options.choice == LockChoice.MANUAL) return 0
        val hours = options.hours.toIntOrNull() ?: 0
        val minutes = options.minutes.toIntOrNull() ?: 0
        val error = when {
            hours !in 0..MAX_HOURS -> "Hours must be 0–$MAX_HOURS."
            minutes !in 0..59 -> "Minutes must be 0–59."
            hours * 60 + minutes < AppLockState.MIN_TIMED_LOCK_MINUTES -> "Choose at least 1 minute."
            else -> null
        }
        if (error != null) {
            _lockOptions.update { it.copy(error = error) }
            return null
        }
        return hours * 60 + minutes
    }

    fun confirmLock() {
        val options = _lockOptions.value
        if (options.busy) return
        val minutes = validatedLockMinutes() ?: return
        val command = if (options.choice == LockChoice.MANUAL) {
            LockCommand.LockManual(CommandSource.LOCAL_UI, LOCAL_ACTOR)
        } else {
            LockCommand.LockTimed(CommandSource.LOCAL_UI, LOCAL_ACTOR, minutes)
        }
        _lockOptions.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            when (val result = controller.dispatch(command)) {
                CommandResult.Success -> {
                    _lockOptions.update { it.copy(busy = false) }
                    closeDialog()
                    _message.value = "Locked. Reels & Shorts are blocked."
                }

                is CommandResult.Rejected -> _lockOptions.update {
                    it.copy(busy = false, error = result.reason.userMessage)
                }
            }
        }
    }

    // ================================================================== setup / admin / slots

    fun arm() {
        refreshPermissions()
        viewModelScope.launch {
            when (val result = controller.arm(_permissions.value)) {
                CommandResult.Success -> {
                    closeDialog()
                    _message.value = "Blocker armed. Tap Lock Reels whenever you're ready."
                }

                is CommandResult.Rejected -> {
                    closeDialog()
                    _message.value = result.reason.userMessage
                }
            }
        }
    }

    fun removePin(slotId: java.util.UUID) {
        viewModelScope.launch {
            val result = controller.removePinSlot(slotId)
            closeDialog()
            _message.value = when (result) {
                CommandResult.Success -> "Friend PIN removed."
                is CommandResult.Rejected -> result.reason.userMessage
            }
        }
    }

    fun disableDeviceAdmin() {
        closeDialog()
        if (!lockState.value.canDisableDeviceAdmin) {
            _message.value = "Must be Unlocked to turn off uninstall protection."
            return
        }
        ReelsDeviceAdminReceiver.deactivate(getApplication())
        _message.value = "Uninstall protection turned off."
        refreshPermissions()
    }

    // ================================================================== v2: paired friends

    fun openPairing() {
        if (!lockState.value.canManageFriends) {
            _message.value = "Must be Unlocked to pair a friend."
            return
        }
        _pairingSession.update { it + 1 }
        _screen.value = AppScreen.PAIRING
    }

    fun closePairing() {
        _screen.value = AppScreen.DASHBOARD
    }

    /** Target role: 15 s scan for friends' requests. */
    fun syncWithFriends() {
        BleSyncForegroundService.syncNow(getApplication())
    }

    /** Target role: low-power listening while Unlocked. */
    fun setBackgroundListening(enabled: Boolean) {
        if (enabled && lockState.value.isLocked) {
            _message.value = "Background listening is only available while Unlocked."
            return
        }
        BleSyncForegroundService.setBackgroundListening(getApplication(), enabled)
    }

    fun stopBluetooth() {
        BleSyncForegroundService.stop(getApplication())
    }

    /** Approver role: ask [friendId]'s phone to unlock (they must approve on their phone). */
    fun sendUnlockToFriend(friendId: java.util.UUID) {
        sendToFriend(friendId, BleCommand(BleCommandType.UNLOCK))
    }

    /** Approver role: confirm the Lock Options dialog opened for a friend. */
    fun confirmFriendLock(friendId: java.util.UUID) {
        val options = _lockOptions.value
        val minutes = validatedLockMinutes() ?: return
        val command = if (options.choice == LockChoice.MANUAL) {
            BleCommand(BleCommandType.LOCK_MANUAL)
        } else {
            BleCommand(BleCommandType.LOCK_TIMED, minutes)
        }
        closeDialog()
        sendToFriend(friendId, command)
    }

    private fun sendToFriend(friendId: java.util.UUID, command: BleCommand) {
        BleSyncForegroundService.advertise(getApplication(), friendId, command)
        _message.value = "Hold the phones close: sending “${describeBleCommand(command)}” for 60 s."
    }

    fun setAllowInstantLock(friendId: java.util.UUID, allow: Boolean) {
        viewModelScope.launch {
            val result = controller.setAllowInstantLock(friendId, allow)
            if (result is CommandResult.Rejected) _message.value = result.reason.userMessage
        }
    }

    fun removeFriend(friendId: java.util.UUID) {
        viewModelScope.launch {
            val result = controller.requestFriendRemoval(friendId)
            closeDialog()
            _message.value = when (result) {
                CommandResult.Success -> if (lockState.value.isLocked) {
                    "Removal scheduled: the friend is removed after a 24 h cooldown."
                } else {
                    "Friend removed."
                }

                is CommandResult.Rejected -> result.reason.userMessage
            }
        }
    }

    fun cancelFriendRemoval(friendId: java.util.UUID) {
        viewModelScope.launch {
            val result = controller.cancelFriendRemoval(friendId)
            _message.value = when (result) {
                CommandResult.Success -> "Removal cancelled."
                is CommandResult.Rejected -> result.reason.userMessage
            }
        }
    }

    fun approvePending(token: String) {
        BleApprovalGate.approve(getApplication(), token)
    }

    fun denyPending(token: String) {
        BleApprovalGate.deny(getApplication(), token)
    }

    override fun onCleared() {
        firstEntry.wipe()
        confirmEntry.wipe()
        super.onCleared()
    }

    private companion object {
        const val LOCAL_ACTOR = "this phone"
        const val MAX_HOURS = 168
    }
}
