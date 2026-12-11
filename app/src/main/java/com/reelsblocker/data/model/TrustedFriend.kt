package com.reelsblocker.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.util.UUID

/**
 * A friend's phone paired by X25519 QR pairing. Its [sharedSecret] authenticates and encrypts
 * every BLE command between the two phones.
 *
 * Storage: the secret is persisted under the JSON key "sharedSecretBase64" as a Base64 string
 * (inside the AES-256-GCM vault), but held in memory as a ByteArray so working copies can be
 * wiped. v1 never wrote any TrustedFriend, so there is nothing to migrate.
 *
 * Protected removal: while ARMED_LOCKED, Remove only starts a 24 h cooldown. The deadline
 * [removalCooldownUntilElapsedMs] is SystemClock.elapsedRealtime()-based and
 * [removalCooldownRemainingMs] is the checkpointed remainder used to resume after a reboot.
 *
 * equals/hashCode compare array contents; toString never prints the secret.
 */
@Serializable
data class TrustedFriend(
    @Serializable(with = UuidSerializer::class)
    val userId: UUID,
    val name: String,
    @SerialName("sharedSecretBase64")
    @Serializable(with = Base64ByteArraySerializer::class)
    val sharedSecret: ByteArray,
    val allowInstantLock: Boolean = false,
    val pairedAtEpochMs: Long,
    val removalCooldownRemainingMs: Long = 0L,
    val removalCooldownUntilElapsedMs: Long? = null,
) {
    val isRemovalPending: Boolean
        get() = removalCooldownUntilElapsedMs != null || removalCooldownRemainingMs > 0L

    /** The friend's 16-byte user ID, as used in BLE authentication tags and AAD. */
    fun userIdBytes(): ByteArray = uuidToBytes(userId)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrustedFriend) return false
        return userId == other.userId &&
            name == other.name &&
            sharedSecret.contentEquals(other.sharedSecret) &&
            allowInstantLock == other.allowInstantLock &&
            pairedAtEpochMs == other.pairedAtEpochMs &&
            removalCooldownRemainingMs == other.removalCooldownRemainingMs &&
            removalCooldownUntilElapsedMs == other.removalCooldownUntilElapsedMs
    }

    override fun hashCode(): Int {
        var result = userId.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + sharedSecret.contentHashCode()
        result = 31 * result + allowInstantLock.hashCode()
        result = 31 * result + pairedAtEpochMs.hashCode()
        result = 31 * result + removalCooldownRemainingMs.hashCode()
        result = 31 * result + (removalCooldownUntilElapsedMs?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String = "TrustedFriend(userId=$userId, name=<redacted>)"

    companion object {
        const val SHARED_SECRET_LENGTH: Int = 32
    }
}

/** Big-endian 16-byte form of a UUID (most significant bits first). */
fun uuidToBytes(uuid: UUID): ByteArray =
    ByteBuffer.allocate(16)
        .putLong(uuid.mostSignificantBits)
        .putLong(uuid.leastSignificantBits)
        .array()
