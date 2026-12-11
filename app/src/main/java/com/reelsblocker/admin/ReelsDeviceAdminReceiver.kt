package com.reelsblocker.admin

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import com.reelsblocker.core.AppComponents
import com.reelsblocker.core.SafeLog
import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.state.LockController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Uninstall protection. While this admin is active Android refuses to uninstall the app; the
 * admin itself requests no policies. While LOCKED the accessibility service keeps the user out
 * of the Device admin settings, so protection can only be removed while UNLOCKED (in-app
 * "Disable Device Admin" button, or Settings).
 */
class ReelsDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        record(context, "Uninstall protection enabled")
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        val locked = LockController.getInstance(context).state.value.isLocked
        return if (locked) {
            "Reels Blocker is LOCKED. Ask a friend to unlock it before turning off uninstall protection."
        } else {
            "Turning this off lets Reels Blocker be uninstalled."
        }
    }

    override fun onDisabled(context: Context, intent: Intent) {
        record(context, "Uninstall protection disabled")
    }

    private fun record(context: Context, message: String) {
        val app = context.applicationContext
        val pending = goAsync()
        scope.launch {
            try {
                withTimeout(RECORD_BUDGET_MS) {
                    LockController.getInstance(app).recordEvent(message, CommandSource.SYSTEM)
                }
            } catch (e: Exception) {
                SafeLog.w("Admin event not recorded", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val RECORD_BUDGET_MS = 8_000L
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun isActive(context: Context): Boolean {
            val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
            return dpm.isAdminActive(AppComponents.deviceAdminReceiver(context))
        }

        /** Removes uninstall protection. The caller must only allow this while UNLOCKED. */
        fun deactivate(context: Context) {
            val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
            dpm.removeActiveAdmin(AppComponents.deviceAdminReceiver(context))
        }
    }
}
