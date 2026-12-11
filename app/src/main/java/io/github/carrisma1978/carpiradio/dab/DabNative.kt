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
     *  Returns "<input diagnostics>;;<result>;;<audio services, "SID<TAB>name" per line>",
     *  result "" = no ensemble. */
    external fun scanChannel(freqHz: Int): String
    /** Discards buffered IQ, collects [ms] ms and returns {rms, clipped fraction}. */
    external fun measure(ms: Int): FloatArray
    /** Starts playing service [sid] on the channel the tuner is on now (blocking, up to ~15 s).
     *  Returns "" on success, otherwise the reason. Feed IQ with push() meanwhile. */
    external fun play(freqHz: Int, sid: Int): String
    external fun stopPlay()
    /** TEST: each DAB play writes dab.mp2 (raw subchannel) and dab.wav (first 30 s decoded) here. */
    external fun setDumpDir(dir: String)
    /** TEST: records [ms] of raw IQ to dab.iq and returns the average spectrum (32 bins of 64 kHz). */
    external fun captureIq(ms: Int): String
    /** TEST: IQ level + FIB errors + SNR over [ms] while playing (gain sweep). */
    external fun sweepPoint(ms: Int): String
    /** Up to out.size samples of 48 kHz interleaved stereo, scaled by [volume]; 0 = none yet. */
    external fun readAudio(out: ShortArray, volume: Float): Int
    /** "<mode> <rate> Hz|frame f aac a rs r|snr s|<dynamic label>" */
    external fun playStatus(): String
    /** Log only: decode speed, audio buffer, underruns, IQ rate and drops. */
    external fun audioStats(): String
    /** TEST: {FIB ok total, FIB bad total, SNR x 10} (screen refresh A/B test). */
    external fun fibCounts(): IntArray
    /** Announcements of the service playing: {ASu flags (FIG 0/18), active ASw flags (FIG 0/19,
     *  seen in the last 3 s), subchannel carrying it (-1), own subchannel, subchannel decoded}. */
    external fun announcements(): IntArray
    /** Decode subchannel [subCh] (an announcement on another service); < 0 = own audio again. */
    external fun switchAudio(subCh: Int): Boolean
    /** Folder for station logos (SPI): <sid hex>.img */
    external fun setLogoDir(dir: String)
    /** Every 0.5 s while playing: starts logo decoding when possible; returns the logo version. */
    external fun pollExtras(): Int
    /** Slideshow: changes when a new slide arrives (or the slide is cleared). */
    external fun slideVersion(): Int
    /** The latest slide (JPEG/PNG bytes), null if none. */
    external fun slide(): ByteArray?
    /** Makes a running scanChannel return early. */
    external fun cancel()

    /** Logs one line proving the decoder is present, e.g. at app start. */
    fun logStatus() {
        if (loaded) Log.i(RadioEngine.TAG, "DAB engine: ${version()}, ${channelSummary()}")
    }
}
