package com.reelsblocker.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.reelsblocker.R
import com.reelsblocker.core.SafeLog
import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.data.model.LockState
import com.reelsblocker.data.model.uuidToBytes
import com.reelsblocker.state.LockController
import com.reelsblocker.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Foreground service (type connectedDevice) that owns every BLE session.
 *
 *  - ACTION_ADVERTISE: APPROVER role — send one command to one paired friend (60 s window).
 *  - ACTION_SYNC_NOW: TARGET role — 15 s low-latency scan for friends' requests.
 *  - ACTION_SET_BACKGROUND: TARGET role — low-power scan while ARMED_UNLOCKED, so friends can
 *    lock you; switched off automatically as soon as you are locked.
 *
 * Started ONLY from explicit user actions in the visible app (never from BOOT_COMPLETED).
 * android:exported="false": other apps cannot start or bind it.
 */
class BleSyncForegroundService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var approver: BleApprover? = null
    private var target: BleTargetScanner? = null
    private var activeScanUntilElapsedMs: Long = 0L
    private var backgroundListening = false
    private var inForeground = false

    private val activeScanTimeout = Runnable { endActiveScan(message = "No friend requests found") }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        scope.launch {
            LockController.getInstance(this@BleSyncForegroundService).state.collect { state ->
                // Background listening is an Unlocked-only feature.
                if (backgroundListening && state.lockState == LockState.ARMED_LOCKED) {
                    setBackgroundListening(false)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground must happen promptly after startForegroundService().
        if (!enterForeground(statusText = "Preparing Bluetooth…")) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_ADVERTISE -> handleAdvertise(intent)
            ACTION_SYNC_NOW -> scope.launch { startActiveScan() }
            ACTION_SET_BACKGROUND -> {
                val enabled = intent.getBooleanExtra(EXTRA_ENABLED, false)
                scope.launch { setBackgroundListening(enabled) }
            }

            ACTION_STOP -> stopEverything()
            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        approver?.stop()
        approver = null
        target?.close()
        target = null
        BleSyncStatus.setActivity(BleActivity.Idle)
        BleSyncStatus.setBackgroundListening(false)
        scope.cancel()
        super.onDestroy()
    }

    // ================================================================== approver

    private fun handleAdvertise(intent: Intent) {
        val friendId = intent.getStringExtra(EXTRA_FRIEND_ID)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val type = BleCommandType.fromCode(intent.getByteExtra(EXTRA_COMMAND_TYPE, 0))
        val minutes = intent.getIntExtra(EXTRA_DURATION_MINUTES, 0)
        val command = if (type == null) null else runCatching { BleCommand(type, minutes) }.getOrNull()
        if (friendId == null || command == null) {
            stopIfIdle()
            return
        }
        scope.launch { startAdvertising(friendId, command) }
    }

    private suspend fun startAdvertising(friendId: UUID, command: BleCommand) {
        val controller = LockController.getInstance(this)
        val identity = controller.localIdentity()
        val friend = controller.trustedFriendsForBle().firstOrNull { it.userId == friendId }
        if (identity == null || friend == null) {
            BleSyncStatus.postMessage("That friend is no longer paired.")
            stopIfIdle()
            return
        }
        approver?.stop()
        val friendName = friend.name
        val description = describeBleCommand(command)
        val session = BleApprover(
            context = this,
            friend = friend,
            myUserId = uuidToBytes(identity.userId),
            command = command,
        ) { outcome -> onApproverFinished(friendName, description, outcome) }
        approver = session
        if (!session.start()) {
            approver = null
            BleSyncStatus.postMessage("Couldn't start Bluetooth advertising. Is Bluetooth on?")
            stopIfIdle()
            return
        }
        BleSyncStatus.setActivity(
            BleActivity.Advertising(
                friendName = friendName,
                commandLabel = description,
                endsAtElapsedMs = SystemClock.elapsedRealtime() + BleProtocolCrypto.ADVERTISE_WINDOW_MS,
            ),
        )
        updateNotification("Sending “$description” to $friendName…")
    }

    private fun onApproverFinished(friendName: String, description: String, outcome: BleApprover.Outcome) {
        approver = null
        val message = when (outcome) {
            BleApprover.Outcome.SENT -> "Sent “$description” to $friendName. They must approve it."
            BleApprover.Outcome.TIMED_OUT -> "$friendName's phone didn't respond within 60 s."
            BleApprover.Outcome.FAILED -> "Bluetooth request to $friendName stopped."
        }
        BleSyncStatus.postMessage(message)
        if (outcome == BleApprover.Outcome.SENT) {
            scope.launch {
                LockController.getInstance(this@BleSyncForegroundService)
                    .recordEvent("Sent “$description” to $friendName via BLE", CommandSource.BLE)
            }
        }
        refreshActivity()
        stopIfIdle()
    }

    // ================================================================== target

    private suspend fun ensureTarget(): BleTargetScanner? {
        target?.let { return it }
        val controller = LockController.getInstance(this)
        val identity = controller.localIdentity() ?: return null
        val friends = controller.trustedFriendsForBle()
        if (friends.isEmpty()) {
            BleSyncStatus.postMessage("Pair a friend first.")
            return null
        }
        val scanner = BleTargetScanner(
            context = this,
            friends = friends,
            myUserId = uuidToBytes(identity.userId),
            onCommand = { friend, command ->
                BleApprovalGate.submit(this, friend.userId, friend.name, friend.allowInstantLock, command)
                if (activeScanUntilElapsedMs > 0L) {
                    endActiveScan(message = "Received a request from ${friend.name}")
                }
            },
            onHandshakeFailed = { friend ->
                BleSyncStatus.postMessage("Couldn't verify ${friend.name}'s request. Try again.")
            },
        )
        target = scanner
        return scanner
    }

    private suspend fun startActiveScan() {
        val scanner = ensureTarget()
        if (scanner == null || !scanner.startScanning(BleTargetScanner.Mode.ACTIVE)) {
            if (scanner != null && !backgroundListening) releaseTarget()
            BleSyncStatus.postMessage("Couldn't start scanning. Is Bluetooth on?")
            stopIfIdle()
            return
        }
        activeScanUntilElapsedMs = SystemClock.elapsedRealtime() + BleProtocolCrypto.ACTIVE_SCAN_WINDOW_MS
        handler.removeCallbacks(activeScanTimeout)
        handler.postDelayed(activeScanTimeout, BleProtocolCrypto.ACTIVE_SCAN_WINDOW_MS)
        refreshActivity()
        updateNotification("Looking for friends nearby…")
    }

    private fun endActiveScan(message: String) {
        if (activeScanUntilElapsedMs == 0L) return
        activeScanUntilElapsedMs = 0L
        handler.removeCallbacks(activeScanTimeout)
        BleSyncStatus.postMessage(message)
        if (backgroundListening) {
            target?.startScanning(BleTargetScanner.Mode.BACKGROUND)
        } else {
            releaseTarget()
        }
        refreshActivity()
        stopIfIdle()
    }

    private suspend fun setBackgroundListening(enabled: Boolean) {
        if (enabled) {
            val state = LockController.getInstance(this).state.value
            if (state.lockState != LockState.ARMED_UNLOCKED) {
                BleSyncStatus.postMessage("Background listening is only available while Unlocked.")
                stopIfIdle()
                return
            }
            val scanner = ensureTarget()
            val started = activeScanUntilElapsedMs > 0L ||
                (scanner != null && scanner.startScanning(BleTargetScanner.Mode.BACKGROUND))
            if (!started) {
                BleSyncStatus.postMessage("Couldn't start background listening. Is Bluetooth on?")
                stopIfIdle()
                return
            }
            backgroundListening = true
            BleSyncStatus.setBackgroundListening(true)
            updateNotification("Listening for friends nearby")
        } else {
            backgroundListening = false
            BleSyncStatus.setBackgroundListening(false)
            if (activeScanUntilElapsedMs == 0L) releaseTarget()
            stopIfIdle()
        }
    }

    private fun releaseTarget() {
        target?.close()
        target = null
    }

    // ================================================================== lifecycle helpers

    private fun refreshActivity() {
        val current = approver
        if (current == null) {
            BleSyncStatus.setActivity(
                if (activeScanUntilElapsedMs > 0L) {
                    BleActivity.ActiveScan(activeScanUntilElapsedMs)
                } else {
                    BleActivity.Idle
                },
            )
        }
    }

    private fun stopEverything() {
        approver?.stop()
        approver = null
        handler.removeCallbacks(activeScanTimeout)
        activeScanUntilElapsedMs = 0L
        backgroundListening = false
        BleSyncStatus.setBackgroundListening(false)
        releaseTarget()
        refreshActivity()
        stopIfIdle()
    }

    private fun stopIfIdle() {
        if (approver != null || activeScanUntilElapsedMs > 0L || backgroundListening) return
        BleSyncStatus.setActivity(BleActivity.Idle)
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        stopSelf()
    }

    private fun enterForeground(statusText: String): Boolean {
        if (!BlePermissions.hasNearbyDevices(this)) {
            BleSyncStatus.postMessage("Allow Nearby devices to use Bluetooth sync.")
            return false
        }
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(statusText),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
            inForeground = true
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException and friends.
            SafeLog.w("Foreground start refused", e)
            false
        } catch (e: SecurityException) {
            SafeLog.w("Foreground start not permitted", e)
            false
        }
    }

    private fun updateNotification(text: String) {
        if (!inForeground) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this,
            REQUEST_STOP,
            Intent(this, BleSyncForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lock)
            .setContentTitle("Reels Blocker · Bluetooth")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(R.drawable.ic_stat_lock, "Stop", stop)
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Bluetooth sync", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Shown while Reels Blocker talks to a paired friend's phone." },
        )
    }

    companion object {
        private const val ACTION_ADVERTISE = "com.reelsblocker.ble.action.ADVERTISE"
        private const val ACTION_SYNC_NOW = "com.reelsblocker.ble.action.SYNC_NOW"
        private const val ACTION_SET_BACKGROUND = "com.reelsblocker.ble.action.SET_BACKGROUND"
        private const val ACTION_STOP = "com.reelsblocker.ble.action.STOP"
        private const val EXTRA_FRIEND_ID = "friend_id"
        private const val EXTRA_COMMAND_TYPE = "command_type"
        private const val EXTRA_DURATION_MINUTES = "duration_minutes"
        private const val EXTRA_ENABLED = "enabled"
        private const val CHANNEL_ID = "ble_sync"
        private const val NOTIFICATION_ID = 3001
        private const val REQUEST_OPEN = 51
        private const val REQUEST_STOP = 52

        /** Approver: send [command] to the paired friend [friendId]. Call from a visible activity. */
        fun advertise(context: Context, friendId: UUID, command: BleCommand) {
            start(
                context,
                Intent(context, BleSyncForegroundService::class.java)
                    .setAction(ACTION_ADVERTISE)
                    .putExtra(EXTRA_FRIEND_ID, friendId.toString())
                    .putExtra(EXTRA_COMMAND_TYPE, command.type.code)
                    .putExtra(EXTRA_DURATION_MINUTES, command.durationMinutes),
            )
        }

        /** Target: 15 s scan for friends' requests ("Sync with Friend"). */
        fun syncNow(context: Context) {
            start(context, Intent(context, BleSyncForegroundService::class.java).setAction(ACTION_SYNC_NOW))
        }

        /** Target: low-power background listening while Unlocked. */
        fun setBackgroundListening(context: Context, enabled: Boolean) {
            start(
                context,
                Intent(context, BleSyncForegroundService::class.java)
                    .setAction(ACTION_SET_BACKGROUND)
                    .putExtra(EXTRA_ENABLED, enabled),
            )
        }

        /** Stops all BLE activity (onDestroy closes the GATT server/client and wipes secrets). */
        fun stop(context: Context) {
            context.stopService(Intent(context, BleSyncForegroundService::class.java))
        }

        private fun start(context: Context, intent: Intent) {
            // Never start a foreground service that couldn't then call startForeground().
            if (!BlePermissions.hasNearbyDevices(context)) {
                BleSyncStatus.postMessage("Allow Nearby devices to use Bluetooth sync.")
                return
            }
            if (!BlePermissions.isBluetoothOn(context)) {
                BleSyncStatus.postMessage("Turn on Bluetooth to sync with friends.")
                return
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {
                SafeLog.w("BLE service start refused", e)
                BleSyncStatus.postMessage("Open Reels Blocker to use Bluetooth sync.")
            }
        }
    }
}
