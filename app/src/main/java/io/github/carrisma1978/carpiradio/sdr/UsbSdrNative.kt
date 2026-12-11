package io.github.carrisma1978.carpiradio.sdr

import android.util.Log
import io.github.carrisma1978.carpiradio.RadioEngine

/** Built-in SDR driver (libcarpisdr.so: librtlsdr + libusb), build 48. */
object UsbSdrNative {
    val loaded: Boolean = try {
        System.loadLibrary("carpisdr")
        true
    } catch (e: Throwable) {
        Log.e(RadioEngine.TAG, "built-in SDR driver library failed to load", e)
        false
    }

    /** Opens the dongle from the UsbDeviceConnection's file descriptor and starts reading.
     *  Returns the tuner type (5 = R820T, rtl_tcp numbering) or < 0 on error. */
    external fun open(fd: Int, devicePath: String): Int
    /** Fills [out] with [n] IQ bytes (u8 I/Q pairs, as rtl_tcp). Returns n,
     *  -1 = dongle stopped or lost, -2 = no samples for 3 s. */
    external fun read(out: ByteArray, n: Int): Int
    /** rtl_tcp command codes (1 frequency, 2 rate, 3 gain mode, 4 gain, 5 ppm, 8 AGC, 0x0e bias-T). */
    external fun command(cmd: Int, value: Int): Int
    /** Stops reading and releases the dongle (safe to call twice). */
    external fun close()
    /** True once samples have arrived since [open], waiting up to [ms] (build 50). */
    external fun waitSamples(ms: Int): Boolean
    /** USB port reset on the connection's file descriptor, dongle closed. 0 or -errno (build 50). */
    external fun resetPort(fd: Int): Int
    /** IQ bytes dropped because the app fell behind (log). */
    external fun dropped(): Long
}
