package com.reelsblocker.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.reelsblocker.core.SafeLog
import com.reelsblocker.state.LockController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * State-preservation receiver.
 *
 *  - BOOT_COMPLETED (manifest): re-anchors the timed lock and PIN cooldown to the new boot's
 *    elapsedRealtime from the checkpointed remaining durations, so a reboot can never shorten
 *    or bypass them. Does NOT start any foreground service (Android 15+ compliant); it only
 *    runs a short goAsync() coroutine.
 *  - ACTION_SHUTDOWN (runtime-registered via [registerShutdownCheckpoint]): writes exact
 *    remaining durations to the vault just before power-off. Since Android 9 this broadcast is
 *    not delivered to manifest receivers, so the accessibility service registers it.
 *
 * Unlocked state survives reboot unchanged (it has no timer).
 */
class BootLockReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_SHUTDOWN) return

        val app = context.applicationContext
        val pending = goAsync()
        receiverScope.launch {
            try {
                val controller = LockController.getInstance(app)
                if (action == Intent.ACTION_BOOT_COMPLETED) {
                    withTimeout(BOOT_BUDGET_MS) { controller.onBootCompleted() }
                } else {
                    withTimeout(SHUTDOWN_BUDGET_MS) { controller.onShutdown() }
                }
            } catch (e: TimeoutCancellationException) {
                SafeLog.w("State checkpoint timed out")
            } catch (e: Exception) {
                SafeLog.w("State checkpoint failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        /** goAsync() receivers get ~10 s; stay well inside it. */
        private const val BOOT_BUDGET_MS = 8_000L

        /** The system waits only briefly for shutdown receivers. */
        private const val SHUTDOWN_BUDGET_MS = 3_000L

        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /**
         * Registers a non-exported runtime receiver for ACTION_SHUTDOWN. Call from the
         * accessibility service's onServiceConnected(); keep the returned instance and pass it
         * to [unregisterShutdownCheckpoint] in onDestroy()/onUnbind().
         */
        fun registerShutdownCheckpoint(context: Context): BootLockReceiver {
            val receiver = BootLockReceiver()
            context.registerReceiver(
                receiver,
                IntentFilter(Intent.ACTION_SHUTDOWN),
                Context.RECEIVER_NOT_EXPORTED,
            )
            return receiver
        }

        fun unregisterShutdownCheckpoint(context: Context, receiver: BootLockReceiver) {
            try {
                context.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                // Already unregistered.
            }
        }
    }
}
