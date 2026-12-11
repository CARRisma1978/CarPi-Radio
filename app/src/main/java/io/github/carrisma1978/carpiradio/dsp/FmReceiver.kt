package io.github.carrisma1978.carpiradio.dsp

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Broadcast FM receiver: rtl_tcp 8-bit IQ in, 48 kHz stereo 16-bit PCM out.
 *
 *  1.44 MS/s IQ (tuner set [OFFSET_HZ] below the station, to keep the RTL DC spike away)
 *   -> mix the station down to 0 Hz -> channel filter (+/-125 kHz), /5 -> 288 kS/s
 *   -> FM discriminator -> composite (MPX) at 288 kS/s
 *   -> 19 kHz pilot tracking -> L+R and L-R (38 kHz) -> 15 kHz filters, /6 -> 48 kHz
 *   -> 50 us de-emphasis (UK/Europe) -> L/R
 *   -> 57 kHz (3x pilot) -> RDS baseband, /24 -> 12 kHz -> [RdsDecoder]
 */
class FmReceiver {
    companion object {
        const val IN_RATE = 1_440_000
        const val OFFSET_HZ = 250_000
        const val IF_RATE = IN_RATE / 5          // 288 kHz
        const val AUDIO_RATE = IF_RATE / 6       // 48 kHz
        const val RDS_RATE = IF_RATE / 24        // 12 kHz
        private const val MAX_DEVIATION = 75_000.0
    }

    // --- channel selection ---
    private val chanTaps = FilterDesign.lowPass(121, 130_000.0, IN_RATE.toDouble(), blackman = false)
    private val chanI = DecimatingFir(chanTaps, 5)
    private val chanQ = DecimatingFir(chanTaps, 5)
    private val mixPeriod = 144 // OFFSET_HZ / IN_RATE = 25/144
    private val mixCos = FloatArray(mixPeriod) { cos(-2 * PI * OFFSET_HZ * it / IN_RATE).toFloat() }
    private val mixSin = FloatArray(mixPeriod) { sin(-2 * PI * OFFSET_HZ * it / IN_RATE).toFloat() }
    private var mixIdx = 0

    // --- demodulator ---
    private var prevI = 0f
    private var prevQ = 0f
    private val demodGain = (IF_RATE / (2 * PI * MAX_DEVIATION)).toFloat()

    // --- pilot tracking (NCO in cycles + measured phase error) ---
    private val pilotNominal = 19_000.0 / IF_RATE
    private var ncoPhase = 0.0
    private var ncoFreq = 0.0
    private var pI = 0f; private var pQ = 0f
    private var pI2 = 0f; private var pQ2 = 0f
    private val pilotAlpha = 0.0017f

    // --- audio ---
    private val audioTaps = FilterDesign.lowPass(301, 16_500.0, IF_RATE.toDouble(), blackman = true)
    private val monoFir = DecimatingFir(audioTaps, 6)
    private val diffFir = DecimatingFir(audioTaps, 6)
    private val deemph = (1.0 - exp(-1.0 / (AUDIO_RATE * 50e-6))).toFloat()
    private var deL = 0f
    private var deR = 0f
    private var dcInL = 0f; private var dcOutL = 0f
    private var dcInR = 0f; private var dcOutR = 0f
    private var blend = 0f   // 0 = mono, 1 = full stereo (smoothed to avoid clicks)

    // --- RDS ---
    private val rdsTaps = FilterDesign.lowPass(265, 2_400.0, IF_RATE.toDouble(), blackman = false)
    private val rdsFirI = DecimatingFir(rdsTaps, 24)
    private val rdsFirQ = DecimatingFir(rdsTaps, 24)
    val rds = RdsDecoder(RDS_RATE.toFloat())

    // --- settings / status ---
    @Volatile var stereoAllowed = true
    @Volatile var volume = 1.0f
    /** Skip the audio filters (muted / TA standby / scanning): RDS and pilot still decoded. */
    @Volatile var rdsOnly = false
    /** RDS input is ignored until this time (System.nanoTime), so samples from the
     *  previous station still buffered in the driver after a retune are not decoded. */
    @Volatile var rdsHoldUntilNs = 0L
    @Volatile var stereo = false; private set
    @Volatile var pilotLevel = 0f; private set

    // Build 43: programme-audio check for the scan/seek (see audioRatioDb). Running sums of
    // the demodulated signal's low band and very high band, never reset (DSP thread only).
    @Volatile private var audLowSum = 0.0
    @Volatile private var audHighSum = 0.0
    private var audLp = 0f
    private var audX1 = 0f
    private var audX2 = 0f
    // Build 45: 4th difference of the discriminator output = noise above ~60 kHz, where a
    // broadcast carries almost nothing; its power falls as 1/SNR (see snrDb).
    @Volatile private var noiseSum = 0.0
    @Volatile private var noiseN = 0.0
    private var audX3 = 0f
    private var audX4 = 0f
    private val audAlpha = (1.0 - exp(-2 * PI * 4000.0 / IF_RATE)).toFloat()

    /** Start point for [audioRatioDb]. */
    fun audioSnapshot() = doubleArrayOf(audLowSum, audHighSum, noiseSum, noiseN)

    /**
     * Low band (one-pole low-pass at 4 kHz) over very high band (second difference, which
     * weights 60-144 kHz most) of the discriminator output since [from], in dB. Broadcast
     * audio sits low; FM noise (no station, or an unmodulated interference carrier) rises
     * with frequency. White noise gives about -21 dB.
     */
    fun audioRatioDb(from: DoubleArray): Float {
        val lo = audLowSum - from[0]
        val hi = audHighSum - from[1]
        if (hi <= 0.0) return -99f
        return (10 * log10(lo / hi + 1e-12)).toFloat()
    }

    /**
     * Signal-to-noise estimate (dB) since [from] (an [audioSnapshot]): mean power of the 4th
     * difference of the discriminator output is about 47 / SNR (simulated, 10-40 dB; full
     * stereo programme caps the estimate near 35 dB). NaN if no samples.
     */
    fun snrDb(from: DoubleArray): Float {
        val n = noiseN - from[3]
        if (n <= 0.0) return Float.NaN
        val p = (noiseSum - from[2]) / n
        return (10 * log10(47.0 / (p + 1e-9))).toFloat()
    }
    @Volatile var signalDb = -99f; private set
    @Volatile var dbgErr = 0f
    @Volatile var dbgNcoFreq = 0.0
    private var levelAcc = 0.0
    private var levelN = 0

    // --- work buffers ---
    private var inI = FloatArray(0); private var inQ = FloatArray(0)
    private var ifI = FloatArray(0); private var ifQ = FloatArray(0)
    private var comp = FloatArray(0); private var diff = FloatArray(0)
    private var r57I = FloatArray(0); private var r57Q = FloatArray(0)
    private var mono = FloatArray(0); private var diffA = FloatArray(0)
    private var rdsI = FloatArray(0); private var rdsQ = FloatArray(0)

    private fun ensure(nIn: Int) {
        if (inI.size >= nIn) return
        inI = FloatArray(nIn); inQ = FloatArray(nIn)
        val nIf = nIn / 5 + 2
        ifI = FloatArray(nIf); ifQ = FloatArray(nIf)
        comp = FloatArray(nIf); diff = FloatArray(nIf)
        r57I = FloatArray(nIf); r57Q = FloatArray(nIf)
        val nAud = nIf / 6 + 2
        mono = FloatArray(nAud); diffA = FloatArray(nAud)
        val nR = nIf / 24 + 2
        rdsI = FloatArray(nR); rdsQ = FloatArray(nR)
    }

    /** Call after retuning: clears pilot lock and RDS. */
    fun resetStation() {
        stereo = false; blend = 0f
        pI = 0f; pQ = 0f; pI2 = 0f; pQ2 = 0f; ncoFreq = 0.0
        rds.reset()
    }

    /** Maximum number of shorts [process] can write for [len] input bytes. */
    fun outputSizeFor(len: Int): Int = (len / 2 / 30 + 4) * 2

    /**
     * @param raw interleaved unsigned 8-bit I/Q from rtl_tcp
     * @param out interleaved L/R 16-bit PCM
     * @return number of shorts written to [out]
     */
    fun process(raw: ByteArray, len: Int, out: ShortArray): Int {
        val nSamp = len / 2
        ensure(nSamp)

        // 1. convert + mix down
        var mi = mixIdx
        var lvl = 0.0
        for (k in 0 until nSamp) {
            val i = ((raw[2 * k].toInt() and 0xFF) - 127.5f) * (1f / 127.5f)
            val q = ((raw[2 * k + 1].toInt() and 0xFF) - 127.5f) * (1f / 127.5f)
            val c = mixCos[mi]
            val s = mixSin[mi]
            inI[k] = i * c - q * s
            inQ[k] = i * s + q * c
            lvl += (i * i + q * q).toDouble()
            mi++; if (mi == mixPeriod) mi = 0
        }
        mixIdx = mi
        levelAcc += lvl; levelN += nSamp

        // 2. channel filter /5
        val nIf = chanI.process(inI, 0, nSamp, ifI, 0)
        chanQ.process(inQ, 0, nSamp, ifQ, 0)

        // 3. demod + pilot + stereo/RDS mixing
        var pi0 = prevI
        var pq0 = prevQ
        var ifPow = 0.0
        var aLo = 0.0
        var aHi = 0.0
        var aNoise = 0.0
        for (k in 0 until nIf) {
            val i = ifI[k]
            val q = ifQ[k]
            ifPow += (i * i + q * q).toDouble()
            val re = i * pi0 + q * pq0
            val im = q * pi0 - i * pq0
            pi0 = i; pq0 = q
            val x = atan2(im, re) * demodGain
            comp[k] = x
            audLp += audAlpha * (x - audLp)
            val d2 = x - 2f * audX1 + audX2
            val d4 = x - 4f * audX1 + 6f * audX2 - 4f * audX3 + audX4
            audX4 = audX3; audX3 = audX2; audX2 = audX1; audX1 = x
            aNoise += (d4 * d4).toDouble()
            aLo += (audLp * audLp).toDouble()
            aHi += (d2 * d2).toDouble()

            // pilot: mix with NCO, two one-pole low-pass stages
            val c1 = Trig.cosC(ncoPhase)
            val s1 = Trig.sinC(ncoPhase)
            pI += pilotAlpha * (x * c1 - pI)
            pQ += pilotAlpha * (-x * s1 - pQ)
            pI2 += pilotAlpha * (pI - pI2)
            pQ2 += pilotAlpha * (pQ - pQ2)
            val errRad = Trig.fastAtan2(pQ2, pI2)
            val err = errRad / (2 * PI)                  // cycles
            val pilotPhase = ncoPhase + err              // feed-forward correction (this sample)
            ncoFreq += 2e-7 * err
            if (ncoFreq > 2e-4) ncoFreq = 2e-4 else if (ncoFreq < -2e-4) ncoFreq = -2e-4
            ncoPhase += pilotNominal + ncoFreq + 0.002 * err
            if (ncoPhase >= 1.0) ncoPhase -= 1.0 else if (ncoPhase < 0.0) ncoPhase += 1.0

            // pilot = cos(2*pi*pilotPhase); the standard's sin(wt) pilot means the
            // 38 kHz L-R carrier sin(2wt) equals -sin(2*2*pi*pilotPhase).
            diff[k] = x * -2f * Trig.sinC(2.0 * pilotPhase)
            val p3 = 3.0 * pilotPhase
            r57I[k] = x * Trig.cosC(p3)
            r57Q[k] = -x * Trig.sinC(p3)
        }
        prevI = pi0; prevQ = pq0
        audLowSum += aLo; audHighSum += aHi; noiseSum += aNoise; noiseN += nIf
        dbgErr = Trig.fastAtan2(pQ2, pI2)
        dbgNcoFreq = ncoFreq

        // status
        val mag = sqrt(pI2 * pI2 + pQ2 * pQ2)
        pilotLevel = mag
        stereo = if (stereo) mag > 0.012f else mag > 0.018f
        if (levelN >= IN_RATE / 4) {
            signalDb = (10 * log10(levelAcc / levelN + 1e-12)).toFloat()
            levelAcc = 0.0; levelN = 0
        }

        // 5. RDS
        val nR = rdsFirI.process(r57I, 0, nIf, rdsI, 0)
        rdsFirQ.process(r57Q, 0, nIf, rdsQ, 0)
        if (System.nanoTime() >= rdsHoldUntilNs) rds.process(rdsI, rdsQ, nR)

        if (rdsOnly) return 0

        // 4. audio
        val nAud = monoFir.process(comp, 0, nIf, mono, 0)
        diffFir.process(diff, 0, nIf, diffA, 0)
        val target = if (stereo && stereoAllowed) 1f else 0f
        val gain = 1.1f * volume
        var o = 0
        for (k in 0 until nAud) {
            blend += 0.0005f * (target - blend)
            val m = mono[k]
            val d = diffA[k] * blend
            deL += deemph * (m + d - deL)
            deR += deemph * (m - d - deR)
            // DC blocker (a tuning offset shows up as DC after the discriminator)
            dcOutL = deL - dcInL + 0.9995f * dcOutL; dcInL = deL
            dcOutR = deR - dcInR + 0.9995f * dcOutR; dcInR = deR
            out[o++] = toShort(dcOutL * gain)
            out[o++] = toShort(dcOutR * gain)
        }
        return o
    }

    private fun toShort(v: Float): Short {
        val s = (v * 32767f).toInt()
        return when {
            s > 32767 -> 32767
            s < -32768 -> -32768
            else -> s
        }.toShort()
    }
}
