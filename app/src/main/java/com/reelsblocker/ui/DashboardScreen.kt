package com.reelsblocker.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.reelsblocker.ble.BleActivity
import com.reelsblocker.ble.BlePermissions
import com.reelsblocker.ble.BleSyncUiState
import com.reelsblocker.data.model.LockMode
import com.reelsblocker.data.model.LockState
import com.reelsblocker.data.vault.KeySecurityLevel
import com.reelsblocker.security.PinManager
import com.reelsblocker.setup.PermissionStatus
import com.reelsblocker.state.LockUiState
import com.reelsblocker.state.TrustedFriendSummary
import java.util.UUID
import com.reelsblocker.ui.components.ConfirmDialog
import com.reelsblocker.ui.components.FriendPinDialog
import com.reelsblocker.ui.components.LockOptionsDialog
import com.reelsblocker.ui.components.UnlockPinDialog
import kotlinx.coroutines.delay

@Composable
fun DashboardRoute(viewModel: DashboardViewModel) {
    val lock by viewModel.lockState.collectAsStateWithLifecycle()
    val permissions by viewModel.permissions.collectAsStateWithLifecycle()
    val dialog by viewModel.dialog.collectAsStateWithLifecycle()
    val pinEntry by viewModel.pinEntry.collectAsStateWithLifecycle()
    val lockOptions by viewModel.lockOptions.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val ble by viewModel.bleStatus.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.refreshPermissions()
        if (!granted) SetupIntents.openNotificationSettings(context)
    }

    // ---- v2: Bluetooth "Nearby devices" + Bluetooth-on gate for every BLE action.
    val pendingBleAction = remember { mutableStateOf<(() -> Unit)?>(null) }
    val enableBluetooth = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val action = pendingBleAction.value
        pendingBleAction.value = null
        if (BlePermissions.isBluetoothOn(context)) action?.invoke() else viewModel.showMessage("Bluetooth is off.")
    }
    val nearbyPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        viewModel.refreshPermissions()
        if (results.values.all { it }) {
            if (BlePermissions.isBluetoothOn(context)) {
                val action = pendingBleAction.value
                pendingBleAction.value = null
                action?.invoke()
            } else {
                enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            }
        } else {
            pendingBleAction.value = null
            viewModel.showMessage("Allow Nearby devices to sync with friends over Bluetooth.")
        }
    }
    val withBluetooth: (() -> Unit) -> Unit = { action ->
        when {
            !BlePermissions.hasNearbyDevices(context) -> {
                pendingBleAction.value = action
                nearbyPermission.launch(BlePermissions.NEARBY_DEVICES)
            }

            !BlePermissions.isBluetoothOn(context) -> {
                pendingBleAction.value = action
                enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            }

            else -> action()
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.refreshPermissions()
        if (granted) viewModel.openPairing() else viewModel.showMessage("Camera access is needed to scan a friend's QR code.")
    }

    val ticking = (lock.isLocked && lock.lockMode == LockMode.TIMED) ||
        lock.pinLockoutUntilElapsedMs != null ||
        lock.trustedFriends.any { it.isRemovalPending } ||
        ble.activity != BleActivity.Idle
    val nowElapsed = rememberElapsedRealtime(ticking)

    LaunchedEffect(ble.lastMessage) {
        val bleMessage = ble.lastMessage
        if (bleMessage != null) {
            viewModel.showMessage(bleMessage)
            com.reelsblocker.ble.BleSyncStatus.messageShown()
        }
    }

    DashboardScreen(
        lock = lock,
        permissions = permissions,
        nowElapsed = nowElapsed,
        message = message,
        onMessageShown = viewModel::messageShown,
        onOpenDialog = viewModel::openDialog,
        onOpenAccessibility = { SetupIntents.openAccessibility(context) },
        onRequestDeviceAdmin = { SetupIntents.requestDeviceAdmin(context) },
        onRequestNotifications = { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) },
        onRequestBattery = { SetupIntents.requestBatteryUnrestricted(context) },
        onOpenAppInfo = { SetupIntents.openAppInfo(context) },
        ble = ble,
        onRequestNearby = { withBluetooth { viewModel.refreshPermissions() } },
        onRequestCamera = { cameraPermission.launch(Manifest.permission.CAMERA) },
        onSyncFriends = { withBluetooth { viewModel.syncWithFriends() } },
        onAddFriend = {
            if (BlePermissions.hasCamera(context)) {
                viewModel.openPairing()
            } else {
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        },
        onBackgroundListen = { enabled ->
            if (enabled) withBluetooth { viewModel.setBackgroundListening(true) } else viewModel.setBackgroundListening(false)
        },
        onStopBluetooth = viewModel::stopBluetooth,
        onUnlockFriend = { id -> withBluetooth { viewModel.sendUnlockToFriend(id) } },
        onInstantLock = viewModel::setAllowInstantLock,
        onCancelRemoval = viewModel::cancelFriendRemoval,
    )

    when (val current = dialog) {
        DashboardDialog.None -> Unit

        DashboardDialog.UnlockPin -> {
            val cooldown = lock.pinCooldownRemainingMs(nowElapsed)
            UnlockPinDialog(
                entry = pinEntry,
                cooldownText = if (cooldown > 0L) "PIN entry paused: ${formatCountdown(cooldown)}" else null,
                onDigit = viewModel::onDigit,
                onBackspace = viewModel::onBackspace,
                onSubmit = viewModel::onPinSubmit,
                onDismiss = viewModel::dismissDialog,
            )
        }

        DashboardDialog.LockOptions -> LockOptionsDialog(
            options = lockOptions,
            onChoice = viewModel::selectLockChoice,
            onHoursChange = viewModel::setLockHours,
            onMinutesChange = viewModel::setLockMinutes,
            onQuickDuration = viewModel::applyQuickDuration,
            onConfirm = viewModel::confirmLock,
            onDismiss = viewModel::dismissDialog,
        )

        DashboardDialog.AddPin -> FriendPinDialog(
            isChange = false,
            friendLabel = pinEntry.label,
            entry = pinEntry,
            onLabelChange = viewModel::setPinLabel,
            onDigit = viewModel::onDigit,
            onBackspace = viewModel::onBackspace,
            onSubmit = viewModel::onPinSubmit,
            onDismiss = viewModel::dismissDialog,
        )

        is DashboardDialog.ChangePin -> FriendPinDialog(
            isChange = true,
            friendLabel = current.label,
            entry = pinEntry,
            onLabelChange = viewModel::setPinLabel,
            onDigit = viewModel::onDigit,
            onBackspace = viewModel::onBackspace,
            onSubmit = viewModel::onPinSubmit,
            onDismiss = viewModel::dismissDialog,
        )

        is DashboardDialog.ConfirmRemovePin -> ConfirmDialog(
            title = "Remove ${current.label}'s PIN?",
            body = "${current.label} will no longer be able to unlock Reels Blocker.",
            confirmLabel = "Remove",
            onConfirm = { viewModel.removePin(current.slotId) },
            onDismiss = viewModel::dismissDialog,
        )

        DashboardDialog.ConfirmArm -> ConfirmDialog(
            title = "Arm the blocker?",
            body = "Once armed, setup can't be undone. You stay Unlocked until you tap Lock Reels; " +
                "after that, only a Friend PIN (or a finished timer) unlocks.",
            confirmLabel = "Arm",
            onConfirm = viewModel::arm,
            onDismiss = viewModel::dismissDialog,
        )

        DashboardDialog.ConfirmDisableAdmin -> ConfirmDialog(
            title = "Turn off uninstall protection?",
            body = "Reels Blocker can then be uninstalled. You can turn it back on from Setup.",
            confirmLabel = "Turn off",
            onConfirm = viewModel::disableDeviceAdmin,
            onDismiss = viewModel::dismissDialog,
        )

        is DashboardDialog.FriendLockOptions -> LockOptionsDialog(
            options = lockOptions,
            onChoice = viewModel::selectLockChoice,
            onHoursChange = viewModel::setLockHours,
            onMinutesChange = viewModel::setLockMinutes,
            onQuickDuration = viewModel::applyQuickDuration,
            onConfirm = { withBluetooth { viewModel.confirmFriendLock(current.friendId) } },
            onDismiss = viewModel::dismissDialog,
            title = "Lock ${current.name}'s Reels",
            footnote = "Sent over Bluetooth for 60 s. ${current.name} must approve it on their phone " +
                "(unless they turned on Allow Instant Lock for you).",
            confirmLabelManual = "Send Lock",
            confirmLabelTimed = "Send Timed Lock",
        )

        is DashboardDialog.ConfirmRemoveFriend -> ConfirmDialog(
            title = "Remove ${current.name}?",
            body = if (current.startsCooldown) {
                "You're Locked, so removal is protected: ${current.name} stays paired for 24 hours, " +
                    "then is removed automatically. You can cancel it until then."
            } else {
                "${current.name}'s phone will no longer be able to lock or unlock this phone."
            },
            confirmLabel = if (current.startsCooldown) "Start 24 h removal" else "Remove",
            onConfirm = { viewModel.removeFriend(current.friendId) },
            onDismiss = viewModel::dismissDialog,
        )
    }
}

@Composable
internal fun rememberElapsedRealtime(ticking: Boolean): Long {
    val now by produceState(initialValue = SystemClock.elapsedRealtime(), ticking) {
        value = SystemClock.elapsedRealtime()
        while (ticking) {
            delay(1_000L)
            value = SystemClock.elapsedRealtime()
        }
    }
    return now
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DashboardScreen(
    lock: LockUiState,
    permissions: PermissionStatus,
    nowElapsed: Long,
    message: String?,
    onMessageShown: () -> Unit,
    onOpenDialog: (DashboardDialog) -> Unit,
    onOpenAccessibility: () -> Unit,
    onRequestDeviceAdmin: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestBattery: () -> Unit,
    onOpenAppInfo: () -> Unit,
    ble: BleSyncUiState,
    onRequestNearby: () -> Unit,
    onRequestCamera: () -> Unit,
    onSyncFriends: () -> Unit,
    onAddFriend: () -> Unit,
    onBackgroundListen: (Boolean) -> Unit,
    onStopBluetooth: () -> Unit,
    onUnlockFriend: (UUID) -> Unit,
    onInstantLock: (UUID, Boolean) -> Unit,
    onCancelRemoval: (UUID) -> Unit,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            onMessageShown()
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Reels Blocker") }) },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        val layoutDirection = LocalLayoutDirection.current
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(
                start = innerPadding.calculateStartPadding(layoutDirection) + 16.dp,
                end = innerPadding.calculateEndPadding(layoutDirection) + 16.dp,
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!lock.isLoaded) {
                item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
                return@LazyColumn
            }
            lock.vaultError?.let { error ->
                item { VaultErrorBanner(error.name) }
            }
            if (lock.persistenceDegraded) {
                item {
                    WarningBanner("Secure storage write failed. The last change is active but may not survive a restart.")
                }
            }
            item { StatusCard(lock, nowElapsed, onOpenDialog) }
            item {
                SetupCard(
                    lock = lock,
                    permissions = permissions,
                    onOpenAccessibility = onOpenAccessibility,
                    onRequestDeviceAdmin = onRequestDeviceAdmin,
                    onRequestNotifications = onRequestNotifications,
                    onRequestBattery = onRequestBattery,
                    onOpenAppInfo = onOpenAppInfo,
                    onRequestNearby = onRequestNearby,
                    onRequestCamera = onRequestCamera,
                    onArm = { onOpenDialog(DashboardDialog.ConfirmArm) },
                    onDisableAdmin = { onOpenDialog(DashboardDialog.ConfirmDisableAdmin) },
                )
            }
            item { FriendPinsCard(lock, onOpenDialog) }
            item {
                TrustedFriendsCard(
                    lock = lock,
                    ble = ble,
                    nowElapsed = nowElapsed,
                    onSyncFriends = onSyncFriends,
                    onAddFriend = onAddFriend,
                    onBackgroundListen = onBackgroundListen,
                    onStopBluetooth = onStopBluetooth,
                    onUnlockFriend = onUnlockFriend,
                    onLockFriend = { friend -> onOpenDialog(DashboardDialog.FriendLockOptions(friend.userId, friend.name)) },
                    onInstantLock = onInstantLock,
                    onRemoveFriend = { friend ->
                        onOpenDialog(DashboardDialog.ConfirmRemoveFriend(friend.userId, friend.name, lock.isLocked))
                    },
                    onCancelRemoval = onCancelRemoval,
                )
            }
            item { ActivityCard(lock) }
        }
    }
}

// ====================================================================== cards

private val CardModifier = Modifier
    .fillMaxWidth()
    .widthIn(max = 640.dp)

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = CardModifier) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            content()
        }
    }
}

@Composable
private fun StatusCard(lock: LockUiState, nowElapsed: Long, onOpenDialog: (DashboardDialog) -> Unit) {
    val colors = when (lock.lockState) {
        LockState.ARMED_LOCKED -> CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        )

        LockState.ARMED_UNLOCKED -> CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )

        LockState.ONBOARDING -> CardDefaults.cardColors()
    }
    Card(modifier = CardModifier, colors = colors) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (lock.lockState) {
                LockState.ONBOARDING -> {
                    Text("Setup", style = MaterialTheme.typography.labelLarge)
                    Text("Complete setup to arm blocker", style = MaterialTheme.typography.headlineSmall)
                    Text("Grant the 4 permissions below and add a Friend PIN or pair a friend.")
                }

                LockState.ARMED_LOCKED -> {
                    Text("LOCKED", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    if (lock.lockMode == LockMode.TIMED) {
                        Text("Unlocks automatically in", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            formatCountdown(lock.lockRemainingMs(nowElapsed)),
                            style = MaterialTheme.typography.displayMedium,
                        )
                    } else {
                        Text("Locked until unlocked manually", style = MaterialTheme.typography.headlineSmall)
                    }
                    Text("YouTube Shorts and Instagram Reels are blocked.")
                    val cooldown = lock.pinCooldownRemainingMs(nowElapsed)
                    if (cooldown > 0L) {
                        Text("PIN entry paused: ${formatCountdown(cooldown)}", fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = { onOpenDialog(DashboardDialog.UnlockPin) },
                        enabled = lock.vaultError == null && lock.pinSlots.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (lock.lockMode == LockMode.TIMED) {
                                "Unlock Early with Friend PIN"
                            } else {
                                "Unlock with Friend PIN"
                            },
                        )
                    }
                }

                LockState.ARMED_UNLOCKED -> {
                    Text("UNLOCKED", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    Text("Unlocked — Reels & Shorts allowed", style = MaterialTheme.typography.headlineSmall)
                    Button(
                        onClick = { onOpenDialog(DashboardDialog.LockOptions) },
                        enabled = lock.canLock,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Lock Reels")
                    }
                    if (!lock.canLock) {
                        Text(
                            "Add a Friend PIN or pair a friend to enable locking.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupCard(
    lock: LockUiState,
    permissions: PermissionStatus,
    onOpenAccessibility: () -> Unit,
    onRequestDeviceAdmin: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestBattery: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onRequestNearby: () -> Unit,
    onRequestCamera: () -> Unit,
    onArm: () -> Unit,
    onDisableAdmin: () -> Unit,
) {
    val editable = !lock.isLocked
    SectionCard("Setup & permissions (${permissions.grantedCount} / ${PermissionStatus.TOTAL})") {
        PermissionRow("Accessibility service", permissions.accessibilityEnabled, editable, onOpenAccessibility)
        PermissionRow("Device admin (uninstall protection)", permissions.deviceAdminActive, editable, onRequestDeviceAdmin)
        PermissionRow("Notifications", permissions.notificationsGranted, editable, onRequestNotifications)
        PermissionRow("Battery: Unrestricted", permissions.batteryUnrestricted, editable, onRequestBattery)

        Text("Optional — friend sync (v2)", style = MaterialTheme.typography.titleSmall)
        PermissionRow("Bluetooth (Nearby devices)", permissions.nearbyDevicesGranted, true, onRequestNearby)
        PermissionRow("Camera (QR pairing)", permissions.cameraGranted, true, onRequestCamera)

        Text("Vault key: ${securityLevelLabel(lock.keySecurityLevel)}", style = MaterialTheme.typography.bodySmall)

        HorizontalDivider()
        Text("Galaxy S24 / Android 14–17 tips", style = MaterialTheme.typography.titleSmall)
        Text(
            "1. If the install or Device admin is refused, turn off Settings > Security and privacy > " +
                "Auto Blocker.\n" +
                "2. If the Accessibility toggle is greyed out (\"Restricted setting\"), try enabling it once, " +
                "then open App info > ⋮ > Allow restricted settings and try again.\n" +
                "3. On Android 17, keep Advanced Protection off, or sideloaded accessibility services are blocked.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = onOpenAppInfo, enabled = editable) { Text("Open App info") }

        if (lock.lockState == LockState.ONBOARDING) {
            val ready = permissions.allGranted && lock.hasRecoveryMethod
            Button(onClick = onArm, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                Text("Arm blocker")
            }
            if (!ready) {
                Text(
                    "Needs all 4 permissions and at least 1 Friend PIN or paired friend.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        } else {
            OutlinedButton(
                onClick = onDisableAdmin,
                enabled = lock.canDisableDeviceAdmin && permissions.deviceAdminActive,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text("Disable Device Admin")
            }
            if (lock.isLocked) {
                Text("Must be Unlocked to change setup.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, enabled: Boolean, onFix: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AssistChip(
            onClick = {},
            enabled = false,
            label = { Text(if (granted) "✓ On" else "✗ Off") },
        )
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        if (!granted) {
            TextButton(onClick = onFix, enabled = enabled) { Text("Grant") }
        }
    }
}

@Composable
private fun FriendPinsCard(lock: LockUiState, onOpenDialog: (DashboardDialog) -> Unit) {
    SectionCard("Friend PINs (${lock.pinSlots.size} / ${PinManager.MAX_SLOTS} configured)") {
        if (!lock.canManagePins) {
            Text(
                "Must be Unlocked to manage PINs",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (lock.pinSlots.isEmpty()) {
            Text("No Friend PINs yet.", style = MaterialTheme.typography.bodyMedium)
        }
        lock.pinSlots.forEach { slot ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(slot.label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                TextButton(
                    onClick = { onOpenDialog(DashboardDialog.ChangePin(slot.id, slot.label)) },
                    enabled = lock.canManagePins,
                ) { Text("Change") }
                TextButton(
                    onClick = { onOpenDialog(DashboardDialog.ConfirmRemovePin(slot.id, slot.label)) },
                    enabled = lock.canManagePins,
                ) { Text("Remove") }
            }
        }
        Button(
            onClick = { onOpenDialog(DashboardDialog.AddPin) },
            enabled = lock.canAddPin,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Add Friend PIN")
        }
    }
}

@Composable
private fun TrustedFriendsCard(
    lock: LockUiState,
    ble: BleSyncUiState,
    nowElapsed: Long,
    onSyncFriends: () -> Unit,
    onAddFriend: () -> Unit,
    onBackgroundListen: (Boolean) -> Unit,
    onStopBluetooth: () -> Unit,
    onUnlockFriend: (UUID) -> Unit,
    onLockFriend: (TrustedFriendSummary) -> Unit,
    onInstantLock: (UUID, Boolean) -> Unit,
    onRemoveFriend: (TrustedFriendSummary) -> Unit,
    onCancelRemoval: (UUID) -> Unit,
) {
    SectionCard("Trusted Friends (BLE)") {
        Text(
            "Paired friends can ask to lock or unlock this phone over encrypted Bluetooth. " +
                "Nothing happens until you approve it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = onSyncFriends,
                enabled = lock.vaultError == null && lock.trustedFriends.isNotEmpty() && ble.activity !is BleActivity.ActiveScan,
                modifier = Modifier.weight(1f),
            ) { Text("Sync with Friend (BLE)") }
            OutlinedButton(
                onClick = onAddFriend,
                enabled = lock.canManageFriends,
                modifier = Modifier.weight(1f),
            ) { Text("Add Friend (QR)") }
        }

        when (val activity = ble.activity) {
            is BleActivity.ActiveScan -> BleProgressRow(
                label = "Scanning for friends… ${secondsLeft(activity.endsAtElapsedMs, nowElapsed)}s",
                onStop = onStopBluetooth,
            )

            is BleActivity.Advertising -> BleProgressRow(
                label = "Sending “${activity.commandLabel}” to ${activity.friendName}… " +
                    "${secondsLeft(activity.endsAtElapsedMs, nowElapsed)}s",
                onStop = onStopBluetooth,
            )

            BleActivity.Idle -> Unit
        }

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Listen for friends while Unlocked", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Low-power background scan so friends can lock you. Turns off when you're locked.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = ble.backgroundListening,
                onCheckedChange = onBackgroundListen,
                enabled = lock.lockState == LockState.ARMED_UNLOCKED && lock.trustedFriends.isNotEmpty(),
            )
        }

        if (!lock.canManageFriends && lock.vaultError == null) {
            Text(
                "Must be Unlocked to pair friends or change Allow Instant Lock.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (lock.trustedFriends.isEmpty()) {
            Text("No paired friends yet.", style = MaterialTheme.typography.bodyMedium)
        }

        lock.trustedFriends.forEach { friend ->
            HorizontalDivider()
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(friend.name, style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onUnlockFriend(friend.userId) }, enabled = lock.vaultError == null) {
                        Text("Unlock")
                    }
                    OutlinedButton(onClick = { onLockFriend(friend) }, enabled = lock.vaultError == null) {
                        Text("Lock…")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "Allow Instant Lock (no approval prompt for their lock requests)",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = friend.allowInstantLock,
                        onCheckedChange = { onInstantLock(friend.userId, it) },
                        enabled = lock.canManageFriends,
                    )
                }
                if (friend.isRemovalPending) {
                    val remaining = friend.removalRemainingMs(nowElapsed)
                    val progress = 1f - remaining.toFloat() / com.reelsblocker.state.AppLockState.FRIEND_REMOVAL_COOLDOWN_MS.toFloat()
                    Text(
                        "Removal in ${formatCountdown(remaining)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = { onCancelRemoval(friend.userId) }) { Text("Cancel removal") }
                } else {
                    TextButton(
                        onClick = { onRemoveFriend(friend) },
                        enabled = lock.vaultError == null,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(if (lock.isLocked) "Remove (24 h cooldown)" else "Remove") }
                }
            }
        }
    }
}

@Composable
private fun BleProgressRow(label: String, onStop: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onStop) { Text("Stop") }
        }
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

private fun secondsLeft(endsAtElapsedMs: Long, nowElapsed: Long): Long =
    ((endsAtElapsedMs - nowElapsed).coerceAtLeast(0L) + 999L) / 1000L

@Composable
private fun ActivityCard(lock: LockUiState) {
    SectionCard("Recent Activity") {
        if (lock.recentActivity.isEmpty()) {
            Text("Nothing yet.", style = MaterialTheme.typography.bodyMedium)
        }
        lock.recentActivity.forEach { entry ->
            Column {
                Text(entry.message, style = MaterialTheme.typography.bodyMedium)
                Text(
                    formatTimestamp(entry.atEpochMs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun VaultErrorBanner(errorName: String) {
    Card(
        modifier = CardModifier,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
        ),
    ) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Secure storage failed its integrity check", style = MaterialTheme.typography.titleMedium)
            Text(
                "Reels Blocker stays LOCKED for safety ($errorName). Restart the phone; if this " +
                    "persists, boot into Safe Mode, turn off its device admin, and uninstall.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun WarningBanner(text: String) {
    Card(
        modifier = CardModifier,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
    ) {
        Text(text, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
    }
}

private fun securityLevelLabel(level: KeySecurityLevel): String = when (level) {
    KeySecurityLevel.STRONGBOX -> "StrongBox (secure element)"
    KeySecurityLevel.TEE -> "TEE (hardware)"
    KeySecurityLevel.SOFTWARE -> "Software"
    KeySecurityLevel.UNKNOWN -> "Not created yet"
}
