package com.reelsblocker.ble

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.reelsblocker.core.SafeLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Handles the Approve / Deny buttons of the BLE approval notification.
 *
 * Declared android:exported="false" and reached only through this app's explicit, immutable
 * PendingIntents. The single-use token is checked (constant time) and burned by
 * BleApprovalGate, so a replayed or forged intent does nothing.
 */
class BleApprovalReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra(BleApprovalGate.EXTRA_TOKEN) ?: return
        val job = when (intent.action) {
            BleApprovalGate.ACTION_APPROVE -> BleApprovalGate.approve(context, token)
            BleApprovalGate.ACTION_DENY -> BleApprovalGate.deny(context, token)
            else -> null
        } ?: return

        val pending = goAsync()
        scope.launch {
            try {
                withTimeout(BUDGET_MS) { job.join() }
            } catch (e: Exception) {
                SafeLog.w("Approval action did not finish", e)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val BUDGET_MS = 8_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
