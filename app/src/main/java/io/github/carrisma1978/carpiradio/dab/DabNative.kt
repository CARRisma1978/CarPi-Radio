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
    /** Band III channel names 5A .. 13F, separated by spaces. */
    external fun channelNames(): String
    external fun channelFrequency(name: String): Int
    /** Raw rtl_tcp IQ bytes (2.048 MS/s) for the decoder. */
    external fun push(data: ByteArray, len: Int)
    /** Checks the channel the tuner is on now (blocking, up to ~20 s).
     *  Returns "<input diagnostics>;;<result>", result "" = no DAB signal. */
    external fun scanChannel(freqHz: Int): String
    /** Discards buffered IQ, collects [ms] ms and returns {rms, clipped fraction}. */
    external fun measure(ms: Int): FloatArray
    /** Makes a running scanChannel return early. */
    external fun cancel()

    /** Logs one line proving the decoder is present, e.g. at app start. */
    fun logStatus() {
        if (loaded) Log.i(RadioEngine.TAG, "DAB engine: ${version()}, ${channelSummary()}")
    }
}
