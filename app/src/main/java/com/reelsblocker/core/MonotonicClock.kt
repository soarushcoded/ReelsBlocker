package com.reelsblocker.core

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/** Sentinel for "boot count could not be read". */
const val UNKNOWN_BOOT_COUNT: Int = -1

/**
 * One consistent reading of every clock the state machine needs.
 *
 * @property elapsedMs   [SystemClock.elapsedRealtime] — monotonic, counts deep sleep, cannot be
 *                       changed by the user. ALL lock / cooldown timing uses only this value.
 * @property epochMs     Wall clock. Used ONLY for human-readable timestamps (activity log,
 *                       PinSlot.createdAtEpochMs). Never used for any security decision.
 * @property bootCount   Settings.Global.BOOT_COUNT — increments on every boot, used to detect
 *                       that elapsedRealtime has reset so timers must be re-anchored.
 */
data class TimeAnchor(
    val elapsedMs: Long,
    val epochMs: Long,
    val bootCount: Int,
)

interface MonotonicClock {
    fun elapsedRealtimeMs(): Long
    fun wallClockMs(): Long
    fun bootCount(): Int

    fun anchor(): TimeAnchor = TimeAnchor(
        elapsedMs = elapsedRealtimeMs(),
        epochMs = wallClockMs(),
        bootCount = bootCount(),
    )
}

class AndroidMonotonicClock(context: Context) : MonotonicClock {

    private val resolver = context.applicationContext.contentResolver

    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()

    override fun wallClockMs(): Long = System.currentTimeMillis()

    override fun bootCount(): Int = try {
        Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT)
    } catch (e: Settings.SettingNotFoundException) {
        UNKNOWN_BOOT_COUNT
    } catch (e: SecurityException) {
        UNKNOWN_BOOT_COUNT
    }
}
