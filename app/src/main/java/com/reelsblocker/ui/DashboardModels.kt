package com.reelsblocker.ui

import java.util.UUID

/** Which modal is open. Lives in the ViewModel so rotation / resizing never closes it. */
sealed interface DashboardDialog {
    data object None : DashboardDialog
    data object UnlockPin : DashboardDialog
    data object LockOptions : DashboardDialog
    data object AddPin : DashboardDialog
    data class ChangePin(val slotId: UUID, val label: String) : DashboardDialog
    data class ConfirmRemovePin(val slotId: UUID, val label: String) : DashboardDialog
    data object ConfirmArm : DashboardDialog
    data object ConfirmDisableAdmin : DashboardDialog

    /** v2: choose Manual / Timed for a BLE lock command sent to a paired friend. */
    data class FriendLockOptions(val friendId: UUID, val name: String) : DashboardDialog

    /** v2: remove a paired friend (immediate while Unlocked, 24 h cooldown while Locked). */
    data class ConfirmRemoveFriend(val friendId: UUID, val name: String, val startsCooldown: Boolean) : DashboardDialog
}

/** Top-level screen inside the single activity. */
enum class AppScreen { DASHBOARD, PAIRING }

enum class PinStage { ENTER, CONFIRM }

/** Secret-free view of the keypad: the digits themselves stay in [PinBuffer]. */
data class PinEntryUi(
    val length: Int = 0,
    val stage: PinStage = PinStage.ENTER,
    val label: String = "",
    val error: String? = null,
    val busy: Boolean = false,
)

enum class LockChoice { MANUAL, TIMED }

data class LockOptionsUi(
    val choice: LockChoice = LockChoice.MANUAL,
    val hours: String = "1",
    val minutes: String = "0",
    val error: String? = null,
    val busy: Boolean = false,
)
