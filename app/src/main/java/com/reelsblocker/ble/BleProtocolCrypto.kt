package com.reelsblocker.ble

import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.data.model.TrustedFriend
import com.reelsblocker.security.HkdfSha256
import com.reelsblocker.security.wipe
import com.reelsblocker.state.AppLockState
import com.reelsblocker.state.LockCommand
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The three commands a paired friend can send. Codes are the on-air commandType byte. */
enum class BleCommandType(val code: Byte) {
    UNLOCK(0x01),
    LOCK_MANUAL(0x02),
    LOCK_TIMED(0x03),
    ;

    companion object {
        fun fromCode(code: Byte): BleCommandType? = entries.firstOrNull { it.code == code }
    }
}

/** A validated command. [durationMinutes] is 0 unless [type] is LOCK_TIMED. */
data class BleCommand(
    val type: BleCommandType,
    val durationMinutes: Int = 0,
) {
    init {
        when (type) {
            BleCommandType.LOCK_TIMED -> require(
                durationMinutes in AppLockState.MIN_TIMED_LOCK_MINUTES..AppLockState.MAX_TIMED_LOCK_MINUTES,
            ) { "Invalid timed-lock duration" }

            else -> require(durationMinutes == 0) { "Duration only valid for LOCK_TIMED" }
        }
    }

    /** Maps to the v1 LockController command seam, attributed to the friend over BLE. */
    fun toLockCommand(friendName: String): LockCommand = when (type) {
        BleCommandType.UNLOCK -> LockCommand.Unlock(CommandSource.BLE, friendName)
        BleCommandType.LOCK_MANUAL -> LockCommand.LockManual(CommandSource.BLE, friendName)
        BleCommandType.LOCK_TIMED -> LockCommand.LockTimed(CommandSource.BLE, friendName, durationMinutes)
    }
}

/**
 * Wire format and cryptography of the v2 BLE protocol. Pure functions: no Bluetooth APIs.
 *
 * Roles: the APPROVER is the friend's phone (GATT server, advertises); the TARGET is the phone
 * being locked/unlocked (GATT client, scans).
 *
 *  Beacon (scan response, manufacturer 0xFFFF, 8 B):
 *      beaconSalt(4) || Trunc4(HMAC(sharedSecret, "BEACON-v2" || beaconSalt))
 *  Step A — CHALLENGE_CHAR write, target -> approver (32 B):
 *      nonce(16) || Trunc16(HMAC(sharedSecret, "CHALLENGE-v2" || nonce || targetUserId))
 *  Step B — RESPONSE_CHAR notify, approver -> target (32 B):
 *      sessionKey = HKDF(sharedSecret, salt = nonce, info = "BLE-CMD-v2" || approverId || targetId)
 *      iv(12) || AES-256-GCM(sessionKey, iv, aad = nonce || approverId || targetId,
 *                            version(1)=0x02 || commandType(1) || durationMinutes(2, BE))
 *  Nothing on air reveals identities, the command or the duration.
 */
object BleProtocolCrypto {

    // ------------------------------------------------------------------ GATT layout
    val SERVICE_UUID: UUID = UUID.fromString("6f2b9c1e-4a7d-4e3b-9c5a-2d8e1f0b7a41")
    val CHALLENGE_CHAR_UUID: UUID = UUID.fromString("6f2b9c1e-4a7d-4e3b-9c5a-2d8e1f0b7a42")
    val RESPONSE_CHAR_UUID: UUID = UUID.fromString("6f2b9c1e-4a7d-4e3b-9c5a-2d8e1f0b7a43")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** 0xFFFF = "no company / testing" Bluetooth SIG manufacturer ID. */
    const val MANUFACTURER_ID: Int = 0xFFFF

    // ------------------------------------------------------------------ sizes and timing
    const val BEACON_SALT_LENGTH: Int = 4
    const val BEACON_TAG_LENGTH: Int = 4
    const val BEACON_LENGTH: Int = BEACON_SALT_LENGTH + BEACON_TAG_LENGTH
    const val NONCE_LENGTH: Int = 16
    const val AUTH_TAG_LENGTH: Int = 16
    const val CHALLENGE_LENGTH: Int = NONCE_LENGTH + AUTH_TAG_LENGTH
    const val IV_LENGTH: Int = 12
    const val PAYLOAD_LENGTH: Int = 4
    const val GCM_TAG_LENGTH: Int = 16
    const val RESPONSE_LENGTH: Int = IV_LENGTH + PAYLOAD_LENGTH + GCM_TAG_LENGTH
    const val SESSION_KEY_LENGTH: Int = 32

    const val PROTOCOL_VERSION: Byte = 0x02
    const val NONCE_TTL_MS: Long = 10_000L
    const val ADVERTISE_WINDOW_MS: Long = 60_000L
    const val ACTIVE_SCAN_WINDOW_MS: Long = 15_000L
    const val REQUESTED_MTU: Int = 512

    private val BEACON_LABEL = "BEACON-v2".toByteArray(Charsets.US_ASCII)
    private val CHALLENGE_LABEL = "CHALLENGE-v2".toByteArray(Charsets.US_ASCII)
    private val COMMAND_LABEL = "BLE-CMD-v2".toByteArray(Charsets.US_ASCII)

    private val secureRandom = SecureRandom()

    // ================================================================== rotating beacon

    /** A fresh 8-byte beacon for one advertising session (new random salt every time). */
    fun newBeacon(sharedSecret: ByteArray): ByteArray {
        val salt = ByteArray(BEACON_SALT_LENGTH).also { secureRandom.nextBytes(it) }
        val tag = beaconTag(sharedSecret, salt)
        try {
            return salt + tag
        } finally {
            tag.wipe()
        }
    }

    /**
     * Identifies which paired friend sent [beacon]. Every friend is checked (no early exit) with
     * constant-time comparison, so timing reveals neither a match nor its position.
     */
    fun identifyBeacon(beacon: ByteArray, friends: List<TrustedFriend>): TrustedFriend? {
        if (beacon.size != BEACON_LENGTH) return null
        val salt = beacon.copyOfRange(0, BEACON_SALT_LENGTH)
        val received = beacon.copyOfRange(BEACON_SALT_LENGTH, BEACON_LENGTH)
        var match: TrustedFriend? = null
        for (friend in friends) {
            val expected = beaconTag(friend.sharedSecret, salt)
            val equal = MessageDigest.isEqual(expected, received)
            if (equal && match == null) match = friend
            expected.wipe()
        }
        return match
    }

    private fun beaconTag(sharedSecret: ByteArray, salt: ByteArray): ByteArray {
        val full = HkdfSha256.hmac(sharedSecret, BEACON_LABEL, salt)
        try {
            return full.copyOf(BEACON_TAG_LENGTH)
        } finally {
            full.wipe()
        }
    }

    // ================================================================== step A: challenge

    /** Target side: 16 random bytes for a new challenge. */
    fun newNonce(): ByteArray = ByteArray(NONCE_LENGTH).also { secureRandom.nextBytes(it) }

    /** Target side: nonce || Trunc16(HMAC(sharedSecret, "CHALLENGE-v2" || nonce || targetId)). */
    fun buildChallenge(sharedSecret: ByteArray, nonce: ByteArray, targetUserId: ByteArray): ByteArray {
        require(nonce.size == NONCE_LENGTH)
        val tag = challengeTag(sharedSecret, nonce, targetUserId)
        try {
            return nonce + tag
        } finally {
            tag.wipe()
        }
    }

    /**
     * Approver side: verifies a 32-byte challenge against the one friend this advertising
     * session is for. Returns a copy of the nonce if authentic, or null. On null the caller
     * must disconnect silently and send nothing (zero-oracle).
     */
    fun verifyChallenge(challenge: ByteArray, sharedSecret: ByteArray, targetUserId: ByteArray): ByteArray? {
        if (challenge.size != CHALLENGE_LENGTH) return null
        val nonce = challenge.copyOfRange(0, NONCE_LENGTH)
        val received = challenge.copyOfRange(NONCE_LENGTH, CHALLENGE_LENGTH)
        val expected = challengeTag(sharedSecret, nonce, targetUserId)
        val valid = MessageDigest.isEqual(expected, received)
        expected.wipe()
        received.wipe()
        if (!valid) {
            nonce.wipe()
            return null
        }
        return nonce
    }

    private fun challengeTag(sharedSecret: ByteArray, nonce: ByteArray, targetUserId: ByteArray): ByteArray {
        val full = HkdfSha256.hmac(sharedSecret, CHALLENGE_LABEL, nonce, targetUserId)
        try {
            return full.copyOf(AUTH_TAG_LENGTH)
        } finally {
            full.wipe()
        }
    }

    // ================================================================== step B/C: command

    /** One-time session key bound to this nonce and both identities. Caller must wipe it. */
    fun deriveSessionKey(
        sharedSecret: ByteArray,
        nonce: ByteArray,
        approverUserId: ByteArray,
        targetUserId: ByteArray,
    ): ByteArray = HkdfSha256.derive(
        ikm = sharedSecret,
        salt = nonce,
        info = COMMAND_LABEL + approverUserId + targetUserId,
        length = SESSION_KEY_LENGTH,
    )

    /** Approver side: the 32-byte RESPONSE_CHAR notification. */
    fun encryptCommand(
        sharedSecret: ByteArray,
        nonce: ByteArray,
        approverUserId: ByteArray,
        targetUserId: ByteArray,
        command: BleCommand,
    ): ByteArray {
        val sessionKey = deriveSessionKey(sharedSecret, nonce, approverUserId, targetUserId)
        val payload = ByteBuffer.allocate(PAYLOAD_LENGTH)
            .put(PROTOCOL_VERSION)
            .put(command.type.code)
            .putShort(command.durationMinutes.toShort())
            .array()
        val iv = ByteArray(IV_LENGTH).also { secureRandom.nextBytes(it) }
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(sessionKey, "AES"),
                GCMParameterSpec(GCM_TAG_LENGTH * 8, iv),
            )
            cipher.updateAAD(nonce + approverUserId + targetUserId)
            val sealed = cipher.doFinal(payload)
            return iv + sealed
        } finally {
            sessionKey.wipe()
            payload.wipe()
        }
    }

    /**
     * Target side: authenticates and decrypts a RESPONSE_CHAR notification. Returns null for
     * anything forged, replayed under another nonce, truncated or malformed.
     */
    fun decryptCommand(
        sharedSecret: ByteArray,
        nonce: ByteArray,
        approverUserId: ByteArray,
        targetUserId: ByteArray,
        response: ByteArray,
    ): BleCommand? {
        if (response.size != RESPONSE_LENGTH) return null
        val sessionKey = deriveSessionKey(sharedSecret, nonce, approverUserId, targetUserId)
        var payload: ByteArray? = null
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(sessionKey, "AES"),
                GCMParameterSpec(GCM_TAG_LENGTH * 8, response, 0, IV_LENGTH),
            )
            cipher.updateAAD(nonce + approverUserId + targetUserId)
            payload = cipher.doFinal(response, IV_LENGTH, response.size - IV_LENGTH)
            return parsePayload(payload)
        } catch (e: AEADBadTagException) {
            return null
        } catch (e: GeneralSecurityException) {
            return null
        } finally {
            sessionKey.wipe()
            payload?.wipe()
        }
    }

    private fun parsePayload(payload: ByteArray): BleCommand? {
        if (payload.size != PAYLOAD_LENGTH || payload[0] != PROTOCOL_VERSION) return null
        val type = BleCommandType.fromCode(payload[1]) ?: return null
        val minutes = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        return try {
            BleCommand(type, minutes)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
}

/**
 * Target-side state for ONE outstanding challenge: the nonce lives at most [BleProtocolCrypto.NONCE_TTL_MS]
 * and is released exactly once ([consume]); every later or late response is rejected (anti-replay).
 */
class ChallengeSession private constructor(
    val friend: TrustedFriend,
    private val nonce: ByteArray,
    private val createdAtElapsedMs: Long,
) {
    private val used = AtomicBoolean(false)

    /**
     * Returns the nonce if this is the first call and it is within its TTL; otherwise null.
     * The session is spent either way.
     */
    fun consume(nowElapsedMs: Long): ByteArray? {
        if (!used.compareAndSet(false, true)) return null
        val fresh = nowElapsedMs - createdAtElapsedMs in 0..BleProtocolCrypto.NONCE_TTL_MS
        return if (fresh) nonce.copyOf() else null
    }

    fun isExpired(nowElapsedMs: Long): Boolean =
        used.get() || nowElapsedMs - createdAtElapsedMs > BleProtocolCrypto.NONCE_TTL_MS

    /** Invalidates the session and wipes the nonce. */
    fun wipe() {
        used.set(true)
        nonce.wipe()
    }

    companion object {
        /**
         * Starts a challenge to [friend] (identified from its beacon). Returns the session and
         * the 32 bytes to write to CHALLENGE_CHAR.
         */
        fun start(
            friend: TrustedFriend,
            myUserId: ByteArray,
            nowElapsedMs: Long,
        ): Pair<ChallengeSession, ByteArray> {
            val nonce = BleProtocolCrypto.newNonce()
            val challenge = BleProtocolCrypto.buildChallenge(friend.sharedSecret, nonce, myUserId)
            return ChallengeSession(friend, nonce, nowElapsedMs) to challenge
        }
    }
}
