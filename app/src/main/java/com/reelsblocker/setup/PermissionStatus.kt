package com.reelsblocker.setup

/**
 * Live status of the four permissions that must be granted before the blocker can be armed, plus
 * the optional Release 2 permissions (never required for arming).
 */
data class PermissionStatus(
    val accessibilityEnabled: Boolean,
    val deviceAdminActive: Boolean,
    val notificationsGranted: Boolean,
    val batteryUnrestricted: Boolean,
    /** v2, optional: Bluetooth "Nearby devices" (scan + connect + advertise) for friend sync. */
    val nearbyDevicesGranted: Boolean = false,
    /** v2, optional: camera for QR pairing. */
    val cameraGranted: Boolean = false,
) {
    val allGranted: Boolean
        get() = accessibilityEnabled && deviceAdminActive && notificationsGranted && batteryUnrestricted

    val grantedCount: Int
        get() = listOf(
            accessibilityEnabled,
            deviceAdminActive,
            notificationsGranted,
            batteryUnrestricted,
        ).count { it }

    companion object {
        const val TOTAL: Int = 4
        val NONE: PermissionStatus = PermissionStatus(
            accessibilityEnabled = false,
            deviceAdminActive = false,
            notificationsGranted = false,
            batteryUnrestricted = false,
        )
    }
}
