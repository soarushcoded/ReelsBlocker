package com.reelsblocker.core

import android.content.ComponentName
import android.content.Context

/**
 * Fully-qualified names of manifest components, referenced by string so that permission checks
 * and Settings intents never depend on the concrete classes (which live in other layers).
 */
object AppComponents {

    const val ACCESSIBILITY_SERVICE_CLASS: String =
        "com.reelsblocker.service.ReelsBlockerAccessibilityService"

    const val DEVICE_ADMIN_RECEIVER_CLASS: String =
        "com.reelsblocker.admin.ReelsDeviceAdminReceiver"

    fun accessibilityService(context: Context): ComponentName =
        ComponentName(context.packageName, ACCESSIBILITY_SERVICE_CLASS)

    fun deviceAdminReceiver(context: Context): ComponentName =
        ComponentName(context.packageName, DEVICE_ADMIN_RECEIVER_CLASS)
}
