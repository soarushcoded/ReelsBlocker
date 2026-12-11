package com.reelsblocker.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * One friend's PIN. Only a PBKDF2-HMAC-SHA256 hash is stored — never the PIN.
 *
 * equals/hashCode compare array contents; toString never prints salt or hash.
 */
@Serializable
data class PinSlot(
    @Serializable(with = UuidSerializer::class)
    val id: UUID,
    val label: String,
    @Serializable(with = Base64ByteArraySerializer::class)
    val salt: ByteArray,
    @Serializable(with = Base64ByteArraySerializer::class)
    val hash: ByteArray,
    val createdAtEpochMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PinSlot) return false
        return id == other.id &&
            label == other.label &&
            salt.contentEquals(other.salt) &&
            hash.contentEquals(other.hash) &&
            createdAtEpochMs == other.createdAtEpochMs
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + salt.contentHashCode()
        result = 31 * result + hash.contentHashCode()
        result = 31 * result + createdAtEpochMs.hashCode()
        return result
    }

    override fun toString(): String = "PinSlot(id=$id, label=<redacted>)"
}
