package com.reelsblocker.security

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * HKDF with HMAC-SHA256 (RFC 5869), plus a small HMAC helper. Pure JCA, no extra Keystore keys.
 *
 * Every intermediate (PRK, T(i) blocks) is wiped before returning. Note that SecretKeySpec keeps
 * its own internal copy of key bytes, which the JCA does not let us clear; those copies are
 * short-lived and become garbage immediately.
 */
object HkdfSha256 {

    private const val HMAC_ALGORITHM = "HmacSHA256"
    private const val HASH_LENGTH = 32

    /** HKDF-Extract then HKDF-Expand to [length] bytes. Caller must wipe the result. */
    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * HASH_LENGTH) { "Invalid HKDF output length" }
        val prk = extract(salt, ikm)
        try {
            return expand(prk, info, length)
        } finally {
            prk.wipe()
        }
    }

    /** HKDF-Extract: PRK = HMAC(salt, ikm). An empty salt becomes 32 zero bytes (RFC 5869). */
    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(HASH_LENGTH) else salt
        return hmac(effectiveSalt, ikm)
    }

    /** HKDF-Expand: T(i) = HMAC(PRK, T(i-1) || info || i). */
    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(prk, HMAC_ALGORITHM))
        val output = ByteArray(length)
        var previous = ByteArray(0)
        var written = 0
        var counter = 1
        try {
            while (written < length) {
                mac.update(previous)
                mac.update(info)
                mac.update(counter.toByte())
                val block = mac.doFinal()
                previous.wipe()
                previous = block
                val take = minOf(block.size, length - written)
                System.arraycopy(block, 0, output, written, take)
                written += take
                counter++
            }
        } finally {
            previous.wipe()
        }
        return output
    }

    /** HMAC-SHA256(key, part1 || part2 || ...). */
    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_ALGORITHM))
        for (part in parts) mac.update(part)
        return mac.doFinal()
    }
}
