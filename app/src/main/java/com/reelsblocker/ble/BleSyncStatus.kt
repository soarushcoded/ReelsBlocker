package com.reelsblocker.ble

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What the BLE foreground service is doing right now (secret-free, for the UI). */
sealed interface BleActivity {
    data object Idle : BleActivity

    /** Approver role: advertising [commandLabel] for [friendName] until [endsAtElapsedMs]. */
    data class Advertising(
        val friendName: String,
        val commandLabel: String,
        val endsAtElapsedMs: Long,
    ) : BleActivity

    /** Target role: 15 s on-demand "Sync with Friend" scan. */
    data class ActiveScan(val endsAtElapsedMs: Long) : BleActivity
}

data class BleSyncUiState(
    val activity: BleActivity = BleActivity.Idle,
    /** Low-power background scan (only while ARMED_UNLOCKED). */
    val backgroundListening: Boolean = false,
    val lastMessage: String? = null,
)

/** Process-wide BLE status, written by BleSyncForegroundService and read by the dashboard. */
object BleSyncStatus {

    private val _state = MutableStateFlow(BleSyncUiState())
    val state: StateFlow<BleSyncUiState> = _state.asStateFlow()

    fun setActivity(activity: BleActivity) {
        _state.update { it.copy(activity = activity) }
    }

    fun setBackgroundListening(listening: Boolean) {
        _state.update { it.copy(backgroundListening = listening) }
    }

    fun postMessage(message: String) {
        _state.update { it.copy(lastMessage = message) }
    }

    fun messageShown() {
        _state.update { it.copy(lastMessage = null) }
    }
}

/** Human wording for a BLE command: "Unlock Reels", "Lock Reels for 1h 30m", ... */
fun describeBleCommand(command: BleCommand): String = when (command.type) {
    BleCommandType.UNLOCK -> "Unlock Reels"
    BleCommandType.LOCK_MANUAL -> "Lock Reels until unlocked manually"
    BleCommandType.LOCK_TIMED -> {
        val hours = command.durationMinutes / 60
        val minutes = command.durationMinutes % 60
        val span = when {
            hours > 0 && minutes > 0 -> "${hours}h ${minutes}m"
            hours > 0 -> "${hours}h"
            else -> "${minutes}m"
        }
        "Lock Reels for $span"
    }
}
