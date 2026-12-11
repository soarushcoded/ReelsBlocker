package com.reelsblocker.security

/** Overwrites a sensitive char buffer (PIN input) with NULs. */
fun CharArray.wipe() {
    fill('\u0000')
}

/** Overwrites a sensitive byte buffer (derived keys, plaintext vault bytes) with zeros. */
fun ByteArray.wipe() {
    fill(0)
}
