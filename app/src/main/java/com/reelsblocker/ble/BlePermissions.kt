package com.reelsblocker.ble

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/** Runtime-permission and adapter checks for BLE and the QR camera. */
object BlePermissions {

    /** Android 12+ "Nearby devices" group: all three are needed (scan, connect, advertise). */
    val NEARBY_DEVICES: Array<String> = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
    )

    fun hasNearbyDevices(context: Context): Boolean = NEARBY_DEVICES.all { granted(context, it) }

    fun hasCamera(context: Context): Boolean = granted(context, Manifest.permission.CAMERA)

    fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    fun isBluetoothOn(context: Context): Boolean = try {
        adapter(context)?.isEnabled == true
    } catch (e: SecurityException) {
        false
    }

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
