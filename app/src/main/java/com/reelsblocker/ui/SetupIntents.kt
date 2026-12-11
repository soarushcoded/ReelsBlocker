package com.reelsblocker.ui

import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.reelsblocker.core.AppComponents
import com.reelsblocker.core.SafeLog

/** Explicit system-settings intents for the onboarding checklist. */
internal object SetupIntents {

    /** Opens this service's own Accessibility page, falling back to the Accessibility list. */
    fun openAccessibility(context: Context) {
        val details = Intent(ACTION_ACCESSIBILITY_DETAILS_SETTINGS)
            .putExtra(Intent.EXTRA_COMPONENT_NAME, AppComponents.accessibilityService(context).flattenToString())
        if (!launch(context, details)) {
            launch(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    fun requestDeviceAdmin(context: Context) {
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AppComponents.deviceAdminReceiver(context))
            .putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Stops Reels Blocker from being uninstalled while it is locked. It requests no " +
                    "other device powers.",
            )
        launch(context, intent)
    }

    fun openNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        launch(context, intent)
    }

    /** System dialog asking to exempt this app from battery optimization ("Unrestricted"). */
    fun requestBatteryUnrestricted(context: Context) {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        )
        if (!launch(context, intent)) {
            launch(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    /** App Info — where Android 13+ shows "Allow restricted settings" for sideloaded apps. */
    fun openAppInfo(context: Context) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        )
        launch(context, intent)
    }

    private fun launch(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        SafeLog.w("Settings screen unavailable", e)
        false
    } catch (e: SecurityException) {
        SafeLog.w("Settings screen not permitted", e)
        false
    }

    private const val ACTION_ACCESSIBILITY_DETAILS_SETTINGS =
        "android.settings.ACCESSIBILITY_DETAILS_SETTINGS"
}
