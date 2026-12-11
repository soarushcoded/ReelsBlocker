package com.reelsblocker.data.model

import kotlinx.serialization.Serializable

/**
 * Top-level app state.
 *
 *  ONBOARDING      -> blocker and anti-tamper inactive; setup in progress.
 *  ARMED_LOCKED    -> Shorts/Reels blocked, anti-tamper active.
 *  ARMED_UNLOCKED  -> armed, but Shorts/Reels allowed (no timer).
 *
 * Once armed, the app can never return to ONBOARDING.
 */
@Serializable
enum class LockState { ONBOARDING, ARMED_LOCKED, ARMED_UNLOCKED }

/** How an ARMED_LOCKED state ends. NONE whenever the state is not ARMED_LOCKED. */
@Serializable
enum class LockMode { NONE, MANUAL, TIMED }

/** Who / what issued a state change. BLE is reserved for Release 2. */
@Serializable
enum class CommandSource { LOCAL_UI, FRIEND_PIN, TIMER, SYSTEM, BLE }
