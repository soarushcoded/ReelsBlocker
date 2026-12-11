package com.reelsblocker.core

import android.util.Log
import com.reelsblocker.BuildConfig

/**
 * The only logging entry point in the app.
 *
 * Rules:
 *  - Only fixed, developer-written event strings are logged. Callers must never pass PINs,
 *    salts, hashes, vault JSON, labels or exception messages.
 *  - For a Throwable only the class name is logged (messages can echo data).
 *  - Nothing is logged in release builds, and R8 additionally strips every android.util.Log call
 *    (see proguard-rules.pro).
 */
internal object SafeLog {

    private const val TAG = "ReelsBlocker"

    fun d(event: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, event)
    }

    fun w(event: String, error: Throwable? = null) {
        if (!BuildConfig.DEBUG) return
        if (error == null) {
            Log.w(TAG, event)
        } else {
            Log.w(TAG, "$event [${error.javaClass.simpleName}]")
        }
    }
}
