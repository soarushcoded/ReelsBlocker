package com.reelsblocker

import android.app.Application
import com.reelsblocker.core.SafeLog
import com.reelsblocker.state.LockController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Loads the encrypted vault as soon as the process starts (activity, accessibility service or
 * boot receiver), so LockController is warm before the first accessibility event.
 */
class ReelsBlockerApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        val controller = LockController.getInstance(this)
        appScope.launch {
            try {
                controller.initialize()
            } catch (e: Exception) {
                SafeLog.w("Controller init failed", e)
            }
        }
    }
}
