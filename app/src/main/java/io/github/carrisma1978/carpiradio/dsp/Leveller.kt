package io.github.carrisma1978.carpiradio.dsp

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Automatic volume levelling (build 57): brings every station, FM and DAB, to about the
 * same loudness. Works on the 48 kHz stereo 16-bit PCM just before it goes to the
 * AudioTrack (FM in the DSP thread, DAB in the DAB audio thread; only one runs at a time).
 *
 *  - Loudness = mean square of the audio after a 150 Hz high-pass (so bass-heavy music
 *    doesn't read louder than it sounds), averaged over about 3 s.
 *  - Quiet blocks (silence, pauses, under -50 dBFS or 20 dB below the average) are not
 *    measured, so the gain doesn't creep up in quiet passages (less "pumping").
 *  - The gain moves slowly towards TARGET (1 dB/s), faster (6 dB/s) for 4 s after a
 *    station change; limits +12 dB / -12 dB.
 *  - A peak limiter stops boosted audio from clipping. The gain ramps across each block,
 *    so changes don't click.
 */
class Leveller {
    companion object {
        const val TARGET_DB = -15f        // high-passed RMS, dBFS (build 58: was -20, which turned typical stations down ~5 dB)
        const val MAX_BOOST_DB = 12f
        const val MAX_CUT_DB = -12f
        private const val RATE = 48_000f
        private const val GATE_ABS_DB = -50f
        private const val GATE_REL_DB = -20f
        private const val SLOW_DB_PER_S = 1f
        private const val FAST_DB_PER_S = 6f
        private const val FAST_MS = 4000L
        private const val CEILING = 31_000f
    }

    @Volatile var enabled = true
    /** Set while another app ducks us: measurements stop so the gain doesn't rise to undo the duck. */
    @Volatile var frozen = false

    /** Average loudness (dBFS) and the gain in use (dB), for the log. */
    @Volatile var loudnessDb = Float.NaN; private set
    @Volatile var gainDb = 0f; private set

    private var meanSq = -1.0              // < 0: nothing measured yet
    private var hpL = 0f; private var hpR = 0f; private var prevL = 0f; private var prevR = 0f
    private val hpA = (1.0 / (1.0 + 2 * Math.PI * 150.0 / RATE)).toFloat()
    private var appliedLin = 1f            // gain used at the end of the last block (after the limiter)
    private var fastUntil = 0L
    @Volatile private var resetPending = false

    /** New station: measure afresh and adjust quickly for a few seconds; the gain is kept. */
    fun stationChanged() { resetPending = true }

    /** Applies the gain in place to [n] interleaved stereo samples. */
    fun process(pcm: ShortArray, n: Int) {
        if (n <= 0) return
        val now = System.currentTimeMillis()
        if (resetPending) {
            resetPending = false
            meanSq = -1.0; fastUntil = now + FAST_MS
        }
        if (!enabled) {
            gainDb = 0f; appliedLin = 1f
            return
        }
        // 1. measure (high-passed mean square of this block)
        var sum = 0.0
        var peak = 0
        var i = 0
        while (i + 1 < n) {
            val l = pcm[i].toFloat(); val r = pcm[i + 1].toFloat()
            hpL = hpA * (hpL + l - prevL); prevL = l
            hpR = hpA * (hpR + r - prevR); prevR = r
            sum += (hpL * hpL + hpR * hpR).toDouble()
            peak = max(peak, max(abs(pcm[i].toInt()), abs(pcm[i + 1].toInt())))
            i += 2
        }
        val frames = n / 2
        val blockMs = frames * 1000f / RATE
        val blockMsq = sum / max(1, n) / (32768.0 * 32768.0)
        val blockDb = (10 * log10(blockMsq + 1e-12)).toFloat()
        val fast = now < fastUntil
        if (!frozen && blockDb > GATE_ABS_DB) {
            val avgDb = if (meanSq > 0) (10 * log10(meanSq)).toFloat() else blockDb
            if (blockDb > avgDb + GATE_REL_DB) {
                val tc = if (fast) 1000f else 3000f          // averaging time, ms
                val a = min(1.0, (blockMs / tc).toDouble())
                meanSq = if (meanSq < 0) blockMsq else meanSq + a * (blockMsq - meanSq)
                loudnessDb = (10 * log10(meanSq)).toFloat()
            }
        }
        // 2. move the gain towards the target
        if (!frozen && meanSq > 0) {
            val want = (TARGET_DB - loudnessDb).coerceIn(MAX_CUT_DB, MAX_BOOST_DB)
            val step = (if (fast) FAST_DB_PER_S else SLOW_DB_PER_S) * blockMs / 1000f
            gainDb += (want - gainDb).coerceIn(-step, step)
        }
        // 3. limiter + apply, ramping from the last block's gain
        var target = 10f.pow(gainDb / 20f)
        if (peak * target > CEILING) target = CEILING / max(1, peak)
        val start = appliedLin
        val d = (target - start) / max(1, frames)
        var g = start
        i = 0
        while (i + 1 < n) {
            g += d
            pcm[i] = clip(pcm[i] * g)
            pcm[i + 1] = clip(pcm[i + 1] * g)
            i += 2
        }
        appliedLin = target
    }

    private fun clip(v: Float): Short = when {
        v > 32767f -> 32767
        v < -32768f -> -32768
        else -> v.toInt().toShort()
    }

    fun logText(): String = if (!enabled) "level off"
        else "level in %.1f dB gain %+.1f dB".format(loudnessDb, gainDb)
}
