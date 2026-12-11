package com.reelsblocker.ble

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.reelsblocker.R
import com.reelsblocker.core.SafeLog
import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.data.model.LockState
import com.reelsblocker.state.CommandResult
import com.reelsblocker.state.LockCommand
import com.reelsblocker.state.LockController
import com.reelsblocker.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/**
 * A cryptographically verified BLE command waiting for the phone owner.
 *
 * [requestToken] is a single-use 128-bit random hex string that exists only in process memory
 * (and inside this app's own immutable, explicit notification PendingIntents).
 */
data class PendingBleCommand(
    val requestToken: String,
    val friendId: UUID,
    val friendName: String,
    val command: LockCommand,
    val bleCommand: BleCommand,
    val expiresAtElapsedMs: Long,
) {
    val description: String
        get() = describeBleCommand(bleCommand)

    override fun toString(): String =
        "PendingBleCommand(friendId=$friendId, type=${bleCommand.type}, token=<redacted>)"
}

/**
 * Owner Approval Gate. A verified BLE command never reaches LockController until the owner taps
 * Approve (in-app dialog while the app is visible; heads-up notification otherwise), except a
 * lock command from a friend with Allow Instant Lock on.
 *
 * Main-thread confined: every entry point runs on the main looper.
 */
object BleApprovalGate {

    const val APPROVAL_WINDOW_MS: Long = 30_000L
    const val ACTION_APPROVE: String = "com.reelsblocker.ble.action.APPROVE"
    const val ACTION_DENY: String = "com.reelsblocker.ble.action.DENY"
    const val EXTRA_TOKEN: String = "com.reelsblocker.ble.extra.TOKEN"

    private const val CHANNEL_APPROVALS = "ble_approvals"
    private const val CHANNEL_INFO = "ble_info"
    private const val NOTIFICATION_APPROVAL_ID = 2001
    private const val NOTIFICATION_INFO_ID = 2002
    private const val TOKEN_BYTES = 16

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val random = SecureRandom()

    private val _pending = MutableStateFlow<PendingBleCommand?>(null)
    val pending: StateFlow<PendingBleCommand?> = _pending.asStateFlow()

    @Volatile
    private var uiVisible: Boolean = false

    // ================================================================== entry points

    /** MainActivity onStart/onStop. Moving to the background re-posts a waiting request. */
    fun setUiVisible(context: Context, visible: Boolean) {
        uiVisible = visible
        val current = _pending.value ?: return
        if (visible) {
            cancelApprovalNotification(context)
        } else if (SystemClock.elapsedRealtime() < current.expiresAtElapsedMs) {
            postApprovalNotification(context.applicationContext, current)
        }
    }

    /** Called by the BLE target after AES-GCM verification succeeded. */
    fun submit(context: Context, friendId: UUID, friendName: String, allowInstantLock: Boolean, command: BleCommand) {
        val app = context.applicationContext
        val controller = LockController.getInstance(app)
        val state = controller.state.value
        val description = describeBleCommand(command)

        val applies = when (command.type) {
            BleCommandType.UNLOCK -> state.lockState == LockState.ARMED_LOCKED
            BleCommandType.LOCK_MANUAL, BleCommandType.LOCK_TIMED -> state.lockState == LockState.ARMED_UNLOCKED
        }
        if (!applies || state.vaultError != null) {
            record(app, "BLE request from $friendName ignored ($description — not applicable now)")
            return
        }

        val lockCommand = command.toLockCommand(friendName)
        if (command.type != BleCommandType.UNLOCK && allowInstantLock) {
            scope.launch {
                when (val result = controller.dispatch(lockCommand)) {
                    CommandResult.Success -> {
                        controller.recordEvent("Instant Lock by $friendName via BLE ($description)", CommandSource.BLE)
                        postInfoNotification(app, "Locked by $friendName", description)
                    }

                    is CommandResult.Rejected -> controller.recordEvent(
                        "Instant Lock by $friendName not applied (${result.reason.userMessage})",
                        CommandSource.BLE,
                    )
                }
            }
            return
        }

        val existing = _pending.value
        if (existing != null && SystemClock.elapsedRealtime() < existing.expiresAtElapsedMs) {
            record(app, "BLE request from $friendName ignored (another request is waiting)")
            return
        }

        val pendingCommand = PendingBleCommand(
            requestToken = newToken(),
            friendId = friendId,
            friendName = friendName,
            command = lockCommand,
            bleCommand = command,
            expiresAtElapsedMs = SystemClock.elapsedRealtime() + APPROVAL_WINDOW_MS,
        )
        _pending.value = pendingCommand
        if (!uiVisible) postApprovalNotification(app, pendingCommand)
        val token = pendingCommand.requestToken
        handler.postDelayed({ expire(app, token) }, APPROVAL_WINDOW_MS)
    }

    /** Approve: validates and burns the token, then runs the command. */
    fun approve(context: Context, token: String): Job? {
        val app = context.applicationContext
        val request = takeIfValid(app, token) ?: return null
        cancelApprovalNotification(app)
        val controller = LockController.getInstance(app)
        return scope.launch {
            when (val result = controller.dispatch(request.command)) {
                CommandResult.Success -> controller.recordEvent(
                    "Approved BLE request from ${request.friendName}: ${request.description}",
                    CommandSource.BLE,
                )

                is CommandResult.Rejected -> controller.recordEvent(
                    "Approved BLE request from ${request.friendName} not applied (${result.reason.userMessage})",
                    CommandSource.BLE,
                )
            }
        }
    }

    /** Deny: validates and burns the token. */
    fun deny(context: Context, token: String): Job? {
        val app = context.applicationContext
        val request = takeIfValid(app, token) ?: return null
        cancelApprovalNotification(app)
        return scope.launch {
            LockController.getInstance(app).recordEvent(
                "Denied BLE request from ${request.friendName}: ${request.description}",
                CommandSource.BLE,
            )
        }
    }

    // ================================================================== token handling

    private fun takeIfValid(context: Context, token: String): PendingBleCommand? {
        val current = _pending.value ?: return null
        val matches = MessageDigest.isEqual(
            current.requestToken.toByteArray(Charsets.US_ASCII),
            token.toByteArray(Charsets.US_ASCII),
        )
        if (!matches) return null
        // Burn first: a second tap, a replayed intent or a late action finds nothing.
        _pending.value = null
        if (SystemClock.elapsedRealtime() >= current.expiresAtElapsedMs) {
            cancelApprovalNotification(context)
            record(context, "BLE request from ${current.friendName} expired: ${current.description}")
            return null
        }
        return current
    }

    private fun expire(context: Context, token: String) {
        val current = _pending.value ?: return
        if (current.requestToken != token) return
        _pending.value = null
        cancelApprovalNotification(context)
        record(context, "BLE request from ${current.friendName} expired: ${current.description}")
    }

    private fun newToken(): String {
        val bytes = ByteArray(TOKEN_BYTES).also { random.nextBytes(it) }
        return bytes.joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun record(context: Context, message: String) {
        scope.launch {
            LockController.getInstance(context.applicationContext).recordEvent(message, CommandSource.BLE)
        }
    }

    // ================================================================== notifications

    private fun canNotify(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_APPROVALS) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_APPROVALS, "Friend requests", NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = "Approve or deny lock/unlock requests from paired friends." },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_INFO) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_INFO, "Friend actions", NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = "Tells you when a friend locked Reels instantly." },
            )
        }
    }

    private fun postApprovalNotification(context: Context, request: PendingBleCommand) {
        if (!canNotify(context)) return
        ensureChannels(context)
        val remaining = (request.expiresAtElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(1_000L)
        val approve = actionIntent(context, ACTION_APPROVE, request.requestToken, REQUEST_CODE_APPROVE)
        val deny = actionIntent(context, ACTION_DENY, request.requestToken, REQUEST_CODE_DENY)
        val notification = NotificationCompat.Builder(context, CHANNEL_APPROVALS)
            .setSmallIcon(R.drawable.ic_stat_lock)
            .setContentTitle("${request.friendName} sent a request")
            .setContentText("${request.friendName} wants to ${request.description}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setTimeoutAfter(remaining)
            .setContentIntent(openAppIntent(context))
            .addAction(
                NotificationCompat.Action.Builder(R.drawable.ic_stat_lock, "Approve", approve)
                    .setAuthenticationRequired(true)
                    .build(),
            )
            .addAction(
                NotificationCompat.Action.Builder(R.drawable.ic_stat_lock, "Deny", deny)
                    .setAuthenticationRequired(true)
                    .build(),
            )
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_APPROVAL_ID, notification)
        } catch (e: SecurityException) {
            SafeLog.w("Approval notification not permitted", e)
        }
    }

    private fun postInfoNotification(context: Context, title: String, text: String) {
        if (!canNotify(context)) return
        ensureChannels(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_INFO)
            .setSmallIcon(R.drawable.ic_stat_lock)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_INFO_ID, notification)
        } catch (e: SecurityException) {
            SafeLog.w("Info notification not permitted", e)
        }
    }

    private fun cancelApprovalNotification(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_APPROVAL_ID)
    }

    /** Explicit (component-targeted), immutable broadcast to our non-exported receiver. */
    private fun actionIntent(context: Context, action: String, token: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, BleApprovalReceiver::class.java)
            .setAction(action)
            .putExtra(EXTRA_TOKEN, token)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_CODE_OPEN,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private const val REQUEST_CODE_APPROVE = 41
    private const val REQUEST_CODE_DENY = 42
    private const val REQUEST_CODE_OPEN = 43
}
