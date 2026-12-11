package com.reelsblocker.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.reelsblocker.R
import com.reelsblocker.core.SafeLog
import com.reelsblocker.ui.MainActivity

/** Status notifications (no secrets, no PIN data). */
internal object LockNotifications {

    private const val CHANNEL_ID = "lock_status"
    private const val TIMED_LOCK_ENDED_ID = 1001

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Lock status",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Tells you when a timed lock ends."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun notifyTimedLockEnded(context: Context) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return

        ensureChannel(context)
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lock)
            .setContentTitle("Timed lock ended")
            .setContentText("Reels & Shorts are allowed again.")
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(TIMED_LOCK_ENDED_ID, notification)
        } catch (e: SecurityException) {
            SafeLog.w("Notification permission revoked", e)
        }
    }
}
