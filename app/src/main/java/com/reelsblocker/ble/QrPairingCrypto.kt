package com.reelsblocker.ble

import com.reelsblocker.data.model.TrustedFriend
import com.reelsblocker.data.model.uuidToBytes
import com.reelsblocker.security.HkdfSha256
import com.reelsblocker.security.wipe
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.KeyAgreement
import javax.security.auth.DestroyFailedException

/** Compact JSON carried in the pairing QR code: {"v":2,"id":"…","name":"…","pub":"…"}. */
@Serializable
data class QrPairingPayload(
    val v: Int,
    val id: String,
    val name: String,
    val pub: String,
)

/** A friend's QR after validation. [publicKey] is the raw 32-byte X25519 public key. */
class ScannedFriend(
    val userId: UUID,
    val name: String,
    val publicKey: ByteArray,
) {
    override fun toString(): String = "ScannedFriend(userId=$userId)"
}

/**
 * Result of the key agreement, held only until the owner taps "Codes Match — Save Friend"
 * (then [toTrustedFriend]) or cancels (then [wipe]).
 */
class PairingSecrets(
    val friend: ScannedFriend,
    private val sharedSecret: ByteArray,
    /** "123 456" — must match the number on the friend's screen. */
    val safetyNumber: String,
) {
    fun toTrustedFriend(pairedAtEpochMs: Long): TrustedFriend = TrustedFriend(
        userId = friend.userId,
        name = friend.name,
        sharedSecret = sharedSecret.copyOf(),
        allowInstantLock = false,
        pairedAtEpochMs = pairedAtEpochMs,
    )

    fun wipe() {
        sharedSecret.wipe()
    }

    override fun toString(): String = "PairingSecrets(friend=${friend.userId})"
}

class PairingException(val reason: Reason) : Exception(reason.name) {
    enum class Reason { NOT_A_PAIRING_CODE, UNSUPPORTED_VERSION, OWN_CODE, INVALID_KEY, KEY_AGREEMENT_FAILED }
}

/**
 * X25519 ECDH mutual QR pairing (native JCA, API 33+, no BouncyCastle).
 *
 * Both phones show their own QR (ephemeral public key) and scan the other's. Each side then
 * computes the same X25519 secret and derives, with HKDF-SHA256 and the two user IDs sorted
 * as salt:
 *   sharedSecret (32 B) — info "ShortsBlocker-BLE-Key-v2"  (stored in the vault)
 *   sasBytes     (4 B)  — info "ShortsBlocker-SAS-v2"      (shown as a 6-digit Safety Number)
 * A man-in-the-middle would end up with different secrets on each side, so the two Safety
 * Numbers would differ; the owners compare them before saving.
 */
object QrPairingCrypto {

    const val QR_VERSION: Int = 2
    const val MAX_NAME_LENGTH: Int = 40

    private const val KEY_INFO = "ShortsBlocker-BLE-Key-v2"
    private const val SAS_INFO = "ShortsBlocker-SAS-v2"
    private const val RAW_KEY_LENGTH = 32
    private const val MAX_QR_TEXT_LENGTH = 512
    private const val SAS_MODULUS = 1_000_000L

    /** DER SubjectPublicKeyInfo header for an X25519 key (OID 1.3.101.110). */
    private val X25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00,
    )

    private val json = Json { ignoreUnknownKeys = true }

    // ------------------------------------------------------------------ our QR

    /** Fresh ephemeral X25519 key pair; generated each time the pairing screen opens. */
    fun generateEphemeralKeyPair(): KeyPair = keyPairGenerator().generateKeyPair()

    /** The QR text for this phone. */
    fun encodeQrPayload(myUserId: UUID, myName: String, keyPair: KeyPair): String {
        val raw = rawPublicKey(keyPair.public)
        val payload = QrPairingPayload(
            v = QR_VERSION,
            id = myUserId.toString(),
            name = sanitizeName(myName).ifEmpty { "Friend" },
            pub = Base64.getEncoder().encodeToString(raw),
        )
        return json.encodeToString(QrPairingPayload.serializer(), payload)
    }

    // ------------------------------------------------------------------ friend's QR

    /** Parses and validates a scanned QR. Rejects malformed input, other versions and our own code. */
    fun decodeQrPayload(text: String, myUserId: UUID): ScannedFriend {
        if (text.length > MAX_QR_TEXT_LENGTH) throw PairingException(PairingException.Reason.NOT_A_PAIRING_CODE)
        val payload = try {
            json.decodeFromString(QrPairingPayload.serializer(), text)
        } catch (e: SerializationException) {
            throw PairingException(PairingException.Reason.NOT_A_PAIRING_CODE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingException.Reason.NOT_A_PAIRING_CODE)
        }
        if (payload.v != QR_VERSION) throw PairingException(PairingException.Reason.UNSUPPORTED_VERSION)

        val userId = try {
            UUID.fromString(payload.id)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingException.Reason.NOT_A_PAIRING_CODE)
        }
        if (userId == myUserId) throw PairingException(PairingException.Reason.OWN_CODE)

        val name = sanitizeName(payload.name)
        if (name.isEmpty()) throw PairingException(PairingException.Reason.NOT_A_PAIRING_CODE)

        val publicKey = try {
            Base64.getDecoder().decode(payload.pub)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingException.Reason.INVALID_KEY)
        }
        if (publicKey.size != RAW_KEY_LENGTH) throw PairingException(PairingException.Reason.INVALID_KEY)
        return ScannedFriend(userId = userId, name = name, publicKey = publicKey)
    }

    // ------------------------------------------------------------------ key agreement

    /**
     * X25519 + HKDF. The raw DH secret is wiped immediately after both HKDF derivations.
     * The caller owns the returned secrets and must call [PairingSecrets.wipe] if not saved.
     */
    fun deriveSecrets(myKeyPair: KeyPair, myUserId: UUID, friend: ScannedFriend): PairingSecrets {
        val peerKey = decodePublicKey(friend.publicKey)
        val dhSecret = try {
            val agreement = KeyAgreement.getInstance("XDH")
            agreement.init(myKeyPair.private)
            agreement.doPhase(peerKey, true)
            agreement.generateSecret()
        } catch (e: GeneralSecurityException) {
            throw PairingException(PairingException.Reason.KEY_AGREEMENT_FAILED)
        } catch (e: IllegalStateException) {
            throw PairingException(PairingException.Reason.KEY_AGREEMENT_FAILED)
        }

        val salt = sortedIdSalt(uuidToBytes(myUserId), uuidToBytes(friend.userId))
        var sasBytes: ByteArray? = null
        try {
            // A low-order peer key yields an all-zero secret: refuse it.
            if (dhSecret.size != RAW_KEY_LENGTH || MessageDigest.isEqual(dhSecret, ByteArray(RAW_KEY_LENGTH))) {
                throw PairingException(PairingException.Reason.KEY_AGREEMENT_FAILED)
            }
            val sharedSecret = HkdfSha256.derive(
                ikm = dhSecret,
                salt = salt,
                info = KEY_INFO.toByteArray(Charsets.UTF_8),
                length = TrustedFriend.SHARED_SECRET_LENGTH,
            )
            sasBytes = HkdfSha256.derive(
                ikm = dhSecret,
                salt = salt,
                info = SAS_INFO.toByteArray(Charsets.UTF_8),
                length = 4,
            )
            return PairingSecrets(
                friend = friend,
                sharedSecret = sharedSecret,
                safetyNumber = formatSafetyNumber(sasBytes),
            )
        } finally {
            dhSecret.wipe()
            sasBytes?.wipe()
            salt.wipe()
        }
    }

    /** Best effort: most providers can't destroy private keys, but try once the screen closes. */
    fun discardKeyPair(keyPair: KeyPair) {
        val private: PrivateKey = keyPair.private
        try {
            private.destroy()
        } catch (e: DestroyFailedException) {
            // Not supported by the platform provider; the key becomes garbage.
        }
    }

    /** 4 bytes -> unsigned 32-bit -> mod 1,000,000 -> "123 456". */
    fun formatSafetyNumber(sasBytes: ByteArray): String {
        require(sasBytes.size == 4)
        val value = ((sasBytes[0].toLong() and 0xFF) shl 24) or
            ((sasBytes[1].toLong() and 0xFF) shl 16) or
            ((sasBytes[2].toLong() and 0xFF) shl 8) or
            (sasBytes[3].toLong() and 0xFF)
        val code = (value % SAS_MODULUS).toInt()
        return String.format(Locale.ROOT, "%03d %03d", code / 1000, code % 1000)
    }

    /** salt = lower(idA, idB) || higher(idA, idB), unsigned lexicographic: identical on both phones. */
    fun sortedIdSalt(idA: ByteArray, idB: ByteArray): ByteArray {
        val aFirst = compareUnsigned(idA, idB) <= 0
        val first = if (aFirst) idA else idB
        val second = if (aFirst) idB else idA
        return first + second
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val length = minOf(a.size, b.size)
        for (i in 0 until length) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private fun sanitizeName(raw: String): String =
        raw.filter { !it.isISOControl() }.trim().take(MAX_NAME_LENGTH)

    // ------------------------------------------------------------------ key encoding

    private fun keyPairGenerator(): KeyPairGenerator = try {
        KeyPairGenerator.getInstance("X25519")
    } catch (e: GeneralSecurityException) {
        KeyPairGenerator.getInstance("XDH")
    }

    private fun keyFactory(): KeyFactory = try {
        KeyFactory.getInstance("XDH")
    } catch (e: GeneralSecurityException) {
        KeyFactory.getInstance("X25519")
    }

    /** Extracts the 32 raw key bytes from the platform's X.509 (SPKI) encoding. */
    private fun rawPublicKey(publicKey: PublicKey): ByteArray {
        val encoded = publicKey.encoded
        return when {
            encoded.size == RAW_KEY_LENGTH -> encoded.copyOf()
            encoded.size == X25519_SPKI_PREFIX.size + RAW_KEY_LENGTH &&
                encoded.copyOfRange(0, X25519_SPKI_PREFIX.size).contentEquals(X25519_SPKI_PREFIX) ->
                encoded.copyOfRange(X25519_SPKI_PREFIX.size, encoded.size)

            else -> throw PairingException(PairingException.Reason.INVALID_KEY)
        }
    }

    private fun decodePublicKey(raw: ByteArray): PublicKey = try {
        keyFactory().generatePublic(X509EncodedKeySpec(X25519_SPKI_PREFIX + raw))
    } catch (e: GeneralSecurityException) {
        throw PairingException(PairingException.Reason.INVALID_KEY)
    }
}
