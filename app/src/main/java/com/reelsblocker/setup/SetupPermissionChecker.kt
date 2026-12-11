package com.reelsblocker.setup

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationManagerCompat
import com.reelsblocker.ble.BlePermissions
import com.reelsblocker.core.AppComponents

/** Reads the live status of every onboarding permission. Cheap; call from onResume. */
object SetupPermissionChecker {

    fun check(context: Context): PermissionStatus {
        val app = context.applicationContext
        return PermissionStatus(
            accessibilityEnabled = isAccessibilityServiceEnabled(app),
            deviceAdminActive = isDeviceAdminActive(app),
            notificationsGranted = NotificationManagerCompat.from(app).areNotificationsEnabled(),
            batteryUnrestricted = isIgnoringBatteryOptimizations(app),
            nearbyDevicesGranted = BlePermissions.hasNearbyDevices(app),
            cameraGranted = BlePermissions.hasCamera(app),
        )
    }

    /**
     * True only if our service is both listed in Settings.Secure and actually bound by the
     * AccessibilityManager (Samsung can list a service that "Restricted settings" kept unbound).
     */
    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val expected = AppComponents.accessibilityService(context)

        val enabledSetting = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledSetting)
        val listed = splitter.any { entry -> ComponentName.unflattenFromString(entry) == expected }
        if (!listed) return false

        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { info ->
                val serviceInfo = info.resolveInfo?.serviceInfo ?: return@any false
                ComponentName(serviceInfo.packageName, serviceInfo.name) == expected
            }
    }

    fun isDeviceAdminActive(context: Context): Boolean {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isAdminActive(AppComponents.deviceAdminReceiver(context))
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java) ?: return false
        return power.isIgnoringBatteryOptimizations(context.packageName)
    }
}
