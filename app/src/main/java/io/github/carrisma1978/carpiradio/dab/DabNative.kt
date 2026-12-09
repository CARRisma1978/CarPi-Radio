package io.github.carrisma1978.carpiradio.dab

import android.util.Log
import io.github.carrisma1978.carpiradio.RadioEngine

/** Kotlin side of the native DAB decoder (libcarpidab.so, welle.io). */
object DabNative {
    /** True once the native library has loaded; false if it failed (FM still works). */
    val loaded: Boolean = try {
        System.loadLibrary("carpidab")
        true
    } catch (e: Throwable) {
        Log.e(RadioEngine.TAG, "DAB library failed to load", e)
        false
    }

    external fun version(): String
    external fun channelSummary(): String

    /** Logs one line proving the decoder is present, e.g. at app start. */
    fun logStatus() {
        if (loaded) Log.i(RadioEngine.TAG, "DAB engine: ${version()}, ${channelSummary()}")
    }
}
