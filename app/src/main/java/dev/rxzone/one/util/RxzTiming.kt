package dev.rxzone.one.util

import android.os.SystemClock
import android.util.Log
import dev.rxzone.one.BuildConfig

/**
 * Monotonic connection lifecycle markers. Values are elapsedRealtime timestamps so UI and
 * daemon-process entries can be correlated without logging profile, host, or credential data.
 */
object RxzTiming {
    private const val TAG = "RXZ-TIMING"

    fun mark(event: String) {
        if (!BuildConfig.DEBUG) return
        // Diagnostics must never affect the caller.
        runCatching {
            Log.i(TAG, "$event elapsed_ms=${SystemClock.elapsedRealtime()}")
        }
    }
}
