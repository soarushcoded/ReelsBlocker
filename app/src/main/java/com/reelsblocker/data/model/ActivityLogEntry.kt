package com.reelsblocker.data.model

import kotlinx.serialization.Serializable

/**
 * One human-readable event in the encrypted activity log.
 *
 * @property atEpochMs  Wall-clock time, display only (never used for timing decisions).
 */
@Serializable
data class ActivityLogEntry(
    val atEpochMs: Long,
    val message: String,
    val source: CommandSource,
)
