package io.github.carrisma1978.carpiradio

import kotlin.math.roundToInt

/**
 * Signal strength as marks out of 10 (build 45), for the station lists and the live bar.
 * First calibration from the 11 Dec bench logs; adjust after the user has seen them.
 */
object SignalMarks {
    /**
     * FM: from the signal-to-noise estimate of FmReceiver.snrDb (discriminator noise above
     * 60 kHz). 8 dB -> 1/10, 28 dB or more -> 10/10; below 5 dB there is no station (0).
     */
    fun fm(snrDb: Float): Int {
        if (snrDb.isNaN() || snrDb < 5f) return 0
        return (1 + (snrDb - 8f) * 9f / 20f).roundToInt().coerceIn(1, 10)
    }

    /**
     * DAB: the lower of an SNR mark (2 dB -> 1, 14 dB -> 10) and a FIB mark (0% of FIBs
     * failing CRC -> 10, 30% or more -> 1); DAB breaks up quickly once FIBs fail.
     * Bench: Heart London (SNR 11, 0%) 8; Virgin 80s (SNR 6, 15%) 4; Capital UK (SNR 0, 30%) 1.
     */
    fun dab(snrDb: Float, fibOk: Int, fibBad: Int): Int {
        val total = fibOk + fibBad
        if (total <= 0) return 0
        val mSnr = 1f + (snrDb - 2f) * 9f / 12f
        val mFib = 10f * (1f - (fibBad.toFloat() / total) / 0.3f)
        return minOf(mSnr, mFib).roundToInt().coerceIn(1, 10)
    }

    /** "■■■■■■■□□□ 7/10", or "" for an unknown mark (< 0). */
    fun bar(mark: Int): String =
        if (mark < 0) "" else "■".repeat(mark) + "□".repeat(10 - mark) + " $mark/10"
}
