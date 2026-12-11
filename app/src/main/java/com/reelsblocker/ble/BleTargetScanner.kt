package com.reelsblocker.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import com.reelsblocker.core.SafeLog
import com.reelsblocker.data.model.TrustedFriend
import com.reelsblocker.security.wipe

/**
 * TARGET role (the phone being locked/unlocked): scans for paired friends' rotating beacons,
 * then runs the authenticated handshake as a GATT client:
 *
 *   connect -> requestMtu(512) -> onMtuChanged -> discoverServices -> enable CCCD on
 *   RESPONSE_CHAR -> onDescriptorWrite -> write 32-byte challenge -> 32-byte AES-GCM response
 *   -> nonce burned -> decrypt/verify -> disconnect -> [onCommand].
 *
 * One handshake at a time. All callbacks are re-posted to the main thread. Owns (and wipes) the
 * friends' secret copies it was given.
 */
@SuppressLint("MissingPermission")
internal class BleTargetScanner(
    private val context: Context,
    private val friends: List<TrustedFriend>,
    private val myUserId: ByteArray,
    private val onCommand: (TrustedFriend, BleCommand) -> Unit,
    private val onHandshakeFailed: (TrustedFriend) -> Unit,
) {

    enum class Mode { ACTIVE, BACKGROUND }

    private val handler = Handler(Looper.getMainLooper())
    private var scanner: BluetoothLeScanner? = null
    private var mode: Mode? = null
    private var scanning = false
    private var closed = false

    private var gatt: BluetoothGatt? = null
    private var handshakeFriend: TrustedFriend? = null
    private var challengeSession: ChallengeSession? = null

    /** Beacons already handled (each advertising session has a unique random salt). */
    private val handledBeacons = LinkedHashMap<String, Long>()

    private val handshakeTimeout = Runnable { endHandshake(success = false) }

    /** Starts (or switches) scanning. Returns false if BLE scanning is unavailable. */
    fun startScanning(newMode: Mode): Boolean {
        if (closed) return false
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        if (!adapter.isEnabled) return false
        val leScanner = adapter.bluetoothLeScanner ?: return false
        scanner = leScanner
        if (scanning && mode == newMode) return true
        stopScanning()
        mode = newMode
        val settings = ScanSettings.Builder()
            .setScanMode(
                if (newMode == Mode.ACTIVE) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_LOW_POWER,
            )
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        // A service-UUID filter is required for scanning with the screen off and keeps the
        // radio from waking the app for unrelated devices.
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BleProtocolCrypto.SERVICE_UUID)).build())
        return try {
            leScanner.startScan(filters, settings, scanCallback)
            scanning = true
            true
        } catch (e: SecurityException) {
            SafeLog.w("Scan permission missing", e)
            false
        } catch (e: IllegalStateException) {
            SafeLog.w("Bluetooth off while scanning", e)
            false
        }
    }

    fun stopScanning() {
        if (!scanning) return
        scanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: RuntimeException) {
            SafeLog.w("Stop scan failed", e)
        }
    }

    /** Stops everything and wipes all secrets. The instance cannot be reused. */
    fun close() {
        if (closed) return
        stopScanning()
        endHandshake(success = false, resume = false)
        closed = true
        friends.forEach { it.sharedSecret.wipe() }
        myUserId.wipe()
    }

    val isScanning: Boolean
        get() = scanning

    // ================================================================== scanning

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val beacon = result.scanRecord?.getManufacturerSpecificData(BleProtocolCrypto.MANUFACTURER_ID)?.copyOf()
                ?: return
            val device = result.device
            handler.post { onBeacon(device, beacon) }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                SafeLog.w("BLE scan failed")
            }
        }
    }

    private fun onBeacon(device: BluetoothDevice, beacon: ByteArray) {
        if (closed || handshakeFriend != null) return
        if (beacon.size != BleProtocolCrypto.BEACON_LENGTH) return
        val key = beacon.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        pruneHandledBeacons()
        if (handledBeacons.containsKey(key)) return

        val friend = BleProtocolCrypto.identifyBeacon(beacon, friends) ?: return
        handledBeacons[key] = SystemClock.elapsedRealtime()
        connect(device, friend)
    }

    private fun pruneHandledBeacons() {
        val cutoff = SystemClock.elapsedRealtime() - BEACON_MEMORY_MS
        val iterator = handledBeacons.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value < cutoff) iterator.remove()
        }
    }

    // ================================================================== GATT handshake

    private fun connect(device: BluetoothDevice, friend: TrustedFriend) {
        stopScanning()
        handshakeFriend = friend
        handler.postDelayed(handshakeTimeout, HANDSHAKE_TIMEOUT_MS)
        gatt = try {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            SafeLog.w("Connect permission missing", e)
            null
        }
        if (gatt == null) endHandshake(success = false)
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g != gatt) return@post
                when {
                    newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS -> {
                        if (!g.requestMtu(BleProtocolCrypto.REQUESTED_MTU)) g.discoverServices()
                    }

                    newState == BluetoothProfile.STATE_DISCONNECTED -> endHandshake(success = false)
                    status != BluetoothGatt.GATT_SUCCESS -> endHandshake(success = false)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (g != gatt) return@post
                if (!g.discoverServices()) endHandshake(success = false)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (g != gatt) return@post
                val service = g.getService(BleProtocolCrypto.SERVICE_UUID)
                val response = service?.getCharacteristic(BleProtocolCrypto.RESPONSE_CHAR_UUID)
                val cccd = response?.getDescriptor(BleProtocolCrypto.CCCD_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || response == null || cccd == null) {
                    endHandshake(success = false)
                    return@post
                }
                if (!g.setCharacteristicNotification(response, true)) {
                    endHandshake(success = false)
                    return@post
                }
                val result = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                if (result != BluetoothStatusCodes.SUCCESS) endHandshake(success = false)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g != gatt) return@post
                val friend = handshakeFriend
                val challengeChar = g.getService(BleProtocolCrypto.SERVICE_UUID)
                    ?.getCharacteristic(BleProtocolCrypto.CHALLENGE_CHAR_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || friend == null || challengeChar == null) {
                    endHandshake(success = false)
                    return@post
                }
                val (session, challenge) = ChallengeSession.start(friend, myUserId, SystemClock.elapsedRealtime())
                challengeSession?.wipe()
                challengeSession = session
                val result = g.writeCharacteristic(
                    challengeChar,
                    challenge,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                )
                challenge.wipe()
                if (result != BluetoothStatusCodes.SUCCESS) endHandshake(success = false)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val copy = value.copyOf()
            handler.post {
                if (g != gatt || characteristic.uuid != BleProtocolCrypto.RESPONSE_CHAR_UUID) {
                    copy.wipe()
                    return@post
                }
                onResponse(copy)
            }
        }
    }

    private fun onResponse(response: ByteArray) {
        val friend = handshakeFriend
        val session = challengeSession
        if (friend == null || session == null) {
            response.wipe()
            endHandshake(success = false)
            return
        }
        // Single use: the nonce is released once, then the session is dead (anti-replay).
        val nonce = session.consume(SystemClock.elapsedRealtime())
        session.wipe()
        challengeSession = null
        if (nonce == null) {
            response.wipe()
            endHandshake(success = false)
            return
        }
        val command = BleProtocolCrypto.decryptCommand(
            sharedSecret = friend.sharedSecret,
            nonce = nonce,
            approverUserId = friend.userIdBytes(),
            targetUserId = myUserId,
            response = response,
        )
        nonce.wipe()
        response.wipe()
        if (command == null) {
            endHandshake(success = false)
            return
        }
        val verifiedFriend = friend
        endHandshake(success = true)
        onCommand(verifiedFriend, command)
    }

    private fun endHandshake(success: Boolean, resume: Boolean = true) {
        handler.removeCallbacks(handshakeTimeout)
        val friend = handshakeFriend
        challengeSession?.wipe()
        challengeSession = null
        gatt?.let { g ->
            try {
                g.disconnect()
                g.close()
            } catch (e: RuntimeException) {
                SafeLog.w("GATT close failed", e)
            }
        }
        gatt = null
        handshakeFriend = null
        if (!success && friend != null && resume) onHandshakeFailed(friend)
        if (resume && !closed) {
            val currentMode = mode
            if (currentMode != null) startScanning(currentMode)
        }
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 12_000L
        const val BEACON_MEMORY_MS = 120_000L
    }
}
