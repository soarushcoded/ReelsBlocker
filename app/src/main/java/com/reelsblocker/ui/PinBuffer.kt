package com.reelsblocker.ui

import com.reelsblocker.security.PinManager
import com.reelsblocker.security.wipe

/**
 * Fixed-size digit buffer behind the on-screen keypad. PINs never become a String (which could
 * not be wiped); the UI only ever sees [length].
 */
internal class PinBuffer(capacity: Int = PinManager.MAX_PIN_LENGTH) {

    private val chars = CharArray(capacity)

    var length: Int = 0
        private set

    fun append(digit: Char): Boolean {
        if (length >= chars.size || digit !in '0'..'9') return false
        chars[length] = digit
        length++
        return true
    }

    fun backspace() {
        if (length == 0) return
        length--
        chars[length] = '\u0000'
    }

    /** A copy for the caller to hand to LockController (which wipes it). */
    fun copyOut(): CharArray = chars.copyOf(length)

    /** Constant-time comparison of two entries (PIN + confirmation). */
    fun sameDigitsAs(other: PinBuffer): Boolean {
        if (length != other.length) return false
        var diff = 0
        for (i in 0 until length) diff = diff or (chars[i].code xor other.chars[i].code)
        return diff == 0
    }

    fun wipe() {
        chars.wipe()
        length = 0
    }
}
