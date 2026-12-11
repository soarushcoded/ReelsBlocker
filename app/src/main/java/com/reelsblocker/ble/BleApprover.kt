package com.reelsblocker.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.reelsblocker.core.SafeLog
import com.reelsblocker.data.model.TrustedFriend
import com.reelsblocker.security.wipe

/**
 * APPROVER role (the friend's phone): GATT server + rotating privacy beacon for one command to
 * one paired friend.
 *
 *  - Advertises for at most [BleProtocolCrypto.ADVERTISE_WINDOW_MS]; stops after the first
 *    valid handshake or on timeout.
 *  - Advertising data: flags + 128-bit service UUID only. Scan response: manufacturer 0xFFFF
 *    with the 8-byte beacon (new random salt per session).
 *  - Zero-oracle: a challenge that fails verification gets no GATT response and no notification;
 *    the client is disconnected and advertising continues for the real target.
 *
 * All callbacks are re-posted to the main thread. Owns (and wipes) its copy of the friend's secret.
 */
@SuppressLint("MissingPermission")
internal class BleApprover(
    private val context: Context,
    private val friend: TrustedFriend,
    private val myUserId: ByteArray,
    private val command: BleCommand,
    private val onFinished: (Outcome) -> Unit,
) {

    enum class Outcome { SENT, TIMED_OUT, FAILED }

    private val handler = Handler(Looper.getMainLooper())
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var responseCharacteristic: BluetoothGattCharacteristic? = null
    private val notificationsEnabled = HashSet<String>()
    private var beacon: ByteArray = ByteArray(0)
    private var advertising = false
    private var finished = false
    private var deliveringTo: String? = null

    private val timeout = Runnable { finish(Outcome.TIMED_OUT) }

    /** @return false if Bluetooth LE peripheral mode is unavailable. */
    fun start(): Boolean {
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return false
        val adapter = manager.adapter ?: return false
        if (!adapter.isEnabled) return false
        advertiser = adapter.bluetoothLeAdvertiser ?: return false
        val server = manager.openGattServer(context, serverCallback) ?: return false
        gattServer = server

        val service = BluetoothGattService(BleProtocolCrypto.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val challenge = BluetoothGattCharacteristic(
            BleProtocolCrypto.CHALLENGE_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val response = BluetoothGattCharacteristic(
            BleProtocolCrypto.RESPONSE_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        response.addDescriptor(
            BluetoothGattDescriptor(
                BleProtocolCrypto.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
        service.addCharacteristic(challenge)
        service.addCharacteristic(response)
        responseCharacteristic = response

        beacon = BleProtocolCrypto.newBeacon(friend.sharedSecret)
        handler.postDelayed(timeout, BleProtocolCrypto.ADVERTISE_WINDOW_MS)
        // Advertising starts in onServiceAdded, once the service is registered.
        if (!server.addService(service)) {
            finish(Outcome.FAILED)
            return false
        }
        return true
    }

    fun stop() {
        finish(Outcome.FAILED)
    }

    // ================================================================== advertising

    private fun startAdvertising() {
        val adv = advertiser ?: return
        if (advertising || finished) return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleProtocolCrypto.SERVICE_UUID))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(BleProtocolCrypto.MANUFACTURER_ID, beacon)
            .build()
        try {
            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
            advertising = true
        } catch (e: SecurityException) {
            SafeLog.w("Advertise permission missing", e)
            finish(Outcome.FAILED)
        } catch (e: IllegalStateException) {
            SafeLog.w("Bluetooth off while advertising", e)
            finish(Outcome.FAILED)
        }
    }

    private fun stopAdvertising() {
        if (!advertising) return
        advertising = false
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (e: RuntimeException) {
            SafeLog.w("Stop advertising failed", e)
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            handler.post {
                advertising = false
                if (errorCode != ADVERTISE_FAILED_ALREADY_STARTED) {
                    SafeLog.w("Advertising failed to start")
                    finish(Outcome.FAILED)
                }
            }
        }
    }

    // ================================================================== GATT server

    private val serverCallback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            handler.post {
                if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising() else finish(Outcome.FAILED)
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    notificationsEnabled.remove(device.address)
                    // Some controllers stop advertising on connect: resume for the real target.
                    if (!finished && deliveringTo == null) {
                        stopAdvertising()
                        startAdvertising()
                    }
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            handler.post {
                val server = gattServer ?: return@post
                val isOurCccd = descriptor.uuid == BleProtocolCrypto.CCCD_UUID &&
                    descriptor.characteristic?.uuid == BleProtocolCrypto.RESPONSE_CHAR_UUID
                if (!isOurCccd || preparedWrite || offset != 0 || value == null) {
                    if (responseNeeded) {
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    }
                    return@post
                }
                if (value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                    notificationsEnabled.add(device.address)
                } else {
                    notificationsEnabled.remove(device.address)
                }
                if (responseNeeded) server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            handler.post {
                val server = gattServer ?: return@post
                val value = if (device.address in notificationsEnabled) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            handler.post {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val copy = value?.copyOf()
            handler.post { handleChallenge(device, requestId, characteristic, preparedWrite, responseNeeded, offset, copy) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post {
                if (device.address != deliveringTo) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    // Give the target a moment to read before tearing down the link.
                    handler.postDelayed({ finish(Outcome.SENT) }, TEARDOWN_DELAY_MS)
                } else {
                    finish(Outcome.FAILED)
                }
            }
        }
    }

    private fun handleChallenge(
        device: BluetoothDevice,
        requestId: Int,
        characteristic: BluetoothGattCharacteristic,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray?,
    ) {
        val server = gattServer ?: return
        val challenge = value?.takeIf { bytes ->
            !finished && deliveringTo == null &&
                characteristic.uuid == BleProtocolCrypto.CHALLENGE_CHAR_UUID &&
                !preparedWrite && offset == 0 &&
                bytes.size == BleProtocolCrypto.CHALLENGE_LENGTH &&
                device.address in notificationsEnabled
        }
        val nonce = challenge?.let { BleProtocolCrypto.verifyChallenge(it, friend.sharedSecret, friend.userIdBytes()) }
        value?.wipe()

        if (nonce == null) {
            // Zero-oracle: no response, no notification, just drop this client.
            dropSilently(device)
            return
        }

        if (responseNeeded) server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        val response = BleProtocolCrypto.encryptCommand(
            sharedSecret = friend.sharedSecret,
            nonce = nonce,
            approverUserId = myUserId,
            targetUserId = friend.userIdBytes(),
            command = command,
        )
        nonce.wipe()
        val characteristicToNotify = responseCharacteristic ?: return finish(Outcome.FAILED)
        deliveringTo = device.address
        stopAdvertising()
        val status = server.notifyCharacteristicChanged(device, characteristicToNotify, false, response)
        if (status != BluetoothGatt.GATT_SUCCESS) {
            deliveringTo = null
            finish(Outcome.FAILED)
        }
    }

    private fun dropSilently(device: BluetoothDevice) {
        notificationsEnabled.remove(device.address)
        try {
            gattServer?.cancelConnection(device)
        } catch (e: RuntimeException) {
            SafeLog.w("Drop connection failed", e)
        }
    }

    // ================================================================== teardown

    private fun finish(outcome: Outcome) {
        if (finished) return
        finished = true
        handler.removeCallbacks(timeout)
        stopAdvertising()
        try {
            gattServer?.close()
        } catch (e: RuntimeException) {
            SafeLog.w("GATT server close failed", e)
        }
        gattServer = null
        notificationsEnabled.clear()
        beacon.wipe()
        friend.sharedSecret.wipe()
        onFinished(outcome)
    }

    private companion object {
        const val TEARDOWN_DELAY_MS = 500L
    }
}
