package io.github.carrisma1978.carpiradio.dsp

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * RDS decoder. Input: complex baseband of the 57 kHz subcarrier (already mixed down
 * using 3x the stereo pilot phase and low-pass filtered), at [sampleRate] (12 kHz).
 *
 * Chain: Costas phase loop -> AGC -> Gardner chip timing (2375 chips/s) ->
 * biphase pairing -> differential decoding -> block sync / CRC -> group decoding
 * (PI, PS name from groups 0A/0B, RadioText from 2A/2B).
 */
class RdsDecoder(sampleRate: Float) {

    // ---- results (read from other threads) ----
    @Volatile var pi: Int = -1; private set
    @Volatile var ps: String = ""; private set
    @Volatile var rt: String = ""; private set
    @Volatile var synced: Boolean = false; private set
    @Volatile var goodBlocks: Long = 0; private set
    @Volatile var badBlocks: Long = 0; private set
    /** Traffic Programme: this station carries traffic announcements. */
    val tp: Boolean get() = tpRx || simTp
    @Volatile private var tpRx = false
    /** Traffic Announcement in progress (debounced: 2 groups in a row). */
    val ta: Boolean get() = taRx || simTa
    @Volatile private var taRx = false

    // ---- TA simulation (test only: Options > Simulate TA) ----
    @Volatile var simTp = false; private set
    @Volatile var simTa = false; private set
    fun simulate(tp: Boolean, ta: Boolean) {
        simTp = tp; simTa = ta
        onChange?.invoke()
    }
    private var taVotes = 0

    /** Called (on the DSP thread) when PS or RT changes. */
    var onChange: (() -> Unit)? = null

    // ---- carrier phase (Costas) ----
    private var psi = 0.0
    private var psiFreq = 0.0
    private var amp = 0.01f

    // ---- chip timing (Gardner) ----
    private val sps = sampleRate / 2375.0f
    private val hist = FloatArray(64)
    private var sampleIdx = 0L
    private var nextStrobe = 8.0
    private var prevChip = 0f
    private var chipCount = 0L

    // ---- biphase pairing ----
    private val pairMetric = FloatArray(2)
    private var bestPair = 0
    private var lastChip = 0f
    private var prevRaw = 0

    // ---- block sync ----
    private var reg = 0
    private var bitCount = 0L
    private var lastCandBit = -1L
    private var lastCandIdx = -1
    private var expected = 0
    private var bitsInBlock = 0
    private val recent = BooleanArray(50)
    private var recentPos = 0
    private var recentBad = 0

    // ---- group assembly ----
    private val blocks = IntArray(4)
    private val valid = BooleanArray(4)

    // ---- text buffers ----
    private val psBuf = CharArray(8) { ' ' }
    private var psSeen = 0
    // Confirmation: a value only counts after it arrives twice in a row, so a
    // corrupted block that slips past the CRC cannot change the display on its own.
    private var piCandidate = -1
    private val psCandidate = IntArray(4) { -1 }
    private val rtBuf = CharArray(64) { ' ' }
    private var rtAb = -1

    fun reset() {
        pi = -1; ps = ""; rt = ""; synced = false
        tpRx = false; taRx = false; taVotes = 0
        psi = 0.0; psiFreq = 0.0; amp = 0.01f
        lastCandIdx = -1; bitsInBlock = 0
        java.util.Arrays.fill(valid, false)
        java.util.Arrays.fill(psBuf, ' '); psSeen = 0
        piCandidate = -1; java.util.Arrays.fill(psCandidate, -1)
        java.util.Arrays.fill(rtBuf, ' '); rtAb = -1
        java.util.Arrays.fill(recent, false); recentBad = 0
        onChange?.invoke()
    }

    fun process(inI: FloatArray, inQ: FloatArray, count: Int) {
        for (k in 0 until count) {
            // Costas loop for BPSK: rotate by -psi
            val c = cos(psi).toFloat()
            val s = sin(psi).toFloat()
            val r = inI[k] * c + inQ[k] * s
            val im = -inI[k] * s + inQ[k] * c
            amp += 0.002f * (abs(r) + abs(im) - amp)
            val a2 = amp * amp + 1e-12f
            var err = (r * im / a2).toDouble()
            if (err > 1.0) err = 1.0 else if (err < -1.0) err = -1.0
            psiFreq += 1e-6 * err
            psi += 0.01 * err + psiFreq
            if (psi > Math.PI) psi -= 2 * Math.PI else if (psi < -Math.PI) psi += 2 * Math.PI

            timing(r / (amp + 1e-9f))
        }
    }

    private fun interp(pos: Double): Float {
        val i0 = Math.floor(pos).toLong()
        val f = (pos - i0).toFloat()
        val a = hist[(i0 and 63).toInt()]
        val b = hist[((i0 + 1) and 63).toInt()]
        return a + (b - a) * f
    }

    private fun timing(x: Float) {
        hist[(sampleIdx and 63).toInt()] = x
        sampleIdx++
        while (nextStrobe < sampleIdx - 1) {
            val cur = interp(nextStrobe)
            val mid = interp(nextStrobe - sps / 2.0)
            var e = mid * (prevChip - cur)
            if (e > 1f) e = 1f else if (e < -1f) e = -1f
            prevChip = cur
            onChip(cur)
            nextStrobe += sps + TIMING_GAIN * e
        }
    }

    private fun onChip(cur: Float) {
        chipCount++
        val d = lastChip - cur
        lastChip = cur
        val par = (chipCount and 1L).toInt()
        pairMetric[par] = pairMetric[par] * 0.995f + abs(d)
        if (pairMetric[1 - par] > pairMetric[par] * 1.2f) {
            // the other pairing is clearly better
            bestPair = 1 - par
        } else if (pairMetric[par] > pairMetric[1 - par] * 1.2f) {
            bestPair = par
        }
        if (par == bestPair) {
            val raw = if (d > 0f) 1 else 0
            val bit = raw xor prevRaw
            prevRaw = raw
            onBit(bit)
        }
    }

    private fun onBit(bit: Int) {
        reg = ((reg shl 1) or bit) and 0x3FFFFFF
        bitCount++
        if (!synced) {
            val idx = blockIndexOf(reg)
            if (idx >= 0) {
                if (lastCandIdx >= 0) {
                    val dist = bitCount - lastCandBit
                    if (dist % 26 == 0L && dist <= 26 * 6) {
                        val ahead = (dist / 26).toInt()
                        if ((lastCandIdx + ahead) % 4 == idx) {
                            synced = true
                            java.util.Arrays.fill(recent, false); recentBad = 0
                            bitsInBlock = 0
                            expected = (idx + 1) % 4
                            handleBlock(idx, reg ushr 10)
                            return
                        }
                    }
                }
                lastCandIdx = idx
                lastCandBit = bitCount
            }
        } else {
            bitsInBlock++
            if (bitsInBlock == 26) {
                bitsInBlock = 0
                val ok = matches(reg, expected)
                val wasBad = recent[recentPos]
                recent[recentPos] = !ok
                if (wasBad) recentBad--
                if (!ok) recentBad++
                recentPos = (recentPos + 1) % recent.size
                if (ok) {
                    goodBlocks++
                    handleBlock(expected, reg ushr 10)
                } else {
                    badBlocks++
                    valid[expected] = false
                }
                if (recentBad > 25) {
                    synced = false
                    lastCandIdx = -1
                }
                expected = (expected + 1) % 4
            }
        }
    }

    private fun handleBlock(idx: Int, data: Int) {
        if (idx == 0) java.util.Arrays.fill(valid, false)
        blocks[idx] = data
        valid[idx] = true
        if (idx == 3) decodeGroup()
    }

    private fun decodeGroup() {
        if (valid[0]) {
            val p = blocks[0]
            if (p == piCandidate && p != pi) {
                // A different station confirmed: drop the old station's text.
                if (pi != -1) clearText()
                pi = p
            }
            piCandidate = p
        }
        if (!valid[1]) return
        val b = blocks[1]
        val type = (b shr 12) and 0xF
        val verB = (b shr 11) and 1
        val d = blocks[3]
        val newTp = (b shr 10) and 1 == 1
        if (newTp != tpRx) { tpRx = newTp; onChange?.invoke() }
        if (type == 0) {
            val taBit = (b shr 4) and 1 == 1 && newTp
            if (taBit) { if (taVotes < 0) taVotes = 0; taVotes++ } else { if (taVotes > 0) taVotes = 0; taVotes-- }
            val newTa = if (taRx) taVotes > -2 else taVotes >= 2
            if (newTa != taRx) { taRx = newTa; onChange?.invoke() }
        }
        when (type) {
            0 -> if (valid[3]) {
                val seg = b and 3
                if (psCandidate[seg] == d) {
                    psBuf[seg * 2] = rdsChar(d shr 8)
                    psBuf[seg * 2 + 1] = rdsChar(d and 0xFF)
                    psSeen = psSeen or (1 shl seg)
                    // Show the name once all 4 segments have been confirmed;
                    // after that, confirmed changes (scrolling names) update it.
                    if (psSeen == 0xF) {
                        val s = String(psBuf)
                        if (s != ps) { ps = s; onChange?.invoke() }
                    }
                }
                psCandidate[seg] = d
            }
            2 -> {
                val seg = b and 0xF
                val ab = (b shr 4) and 1
                if (ab != rtAb) {
                    if (rtAb != -1) java.util.Arrays.fill(rtBuf, ' ')
                    rtAb = ab
                }
                if (verB == 0) {
                    if (valid[2] && valid[3]) {
                        val c = blocks[2]
                        putRt(seg * 4, c shr 8, c and 0xFF, d shr 8, d and 0xFF)
                    }
                } else if (valid[3]) {
                    putRt(seg * 2, d shr 8, d and 0xFF)
                }
            }
        }
    }

    private fun clearText() {
        ps = ""; rt = ""; tpRx = false; taRx = false; taVotes = 0
        java.util.Arrays.fill(psBuf, ' '); psSeen = 0
        java.util.Arrays.fill(psCandidate, -1)
        java.util.Arrays.fill(rtBuf, ' '); rtAb = -1
        onChange?.invoke()
    }

    private fun putRt(pos: Int, vararg chars: Int) {
        for ((i, ch) in chars.withIndex()) {
            if (pos + i < rtBuf.size) rtBuf[pos + i] = if (ch == 0x0D) '\u0000' else rdsChar(ch)
        }
        val end = rtBuf.indexOf('\u0000').let { if (it < 0) rtBuf.size else it }
        val s = String(rtBuf, 0, end).trim()
        if (s != rt) { rt = s; onChange?.invoke() }
    }

    companion object {
        private const val TIMING_GAIN = 0.02

        // offset words A, B, C, D, C'
        private val OFFSETS = intArrayOf(0x0FC, 0x198, 0x168, 0x1B4, 0x350)
        private val OFFSET_IDX = intArrayOf(0, 1, 2, 3, 2)

        fun crc10(data16: Int): Int {
            var v = data16 shl 10
            for (i in 25 downTo 10) {
                if (v and (1 shl i) != 0) v = v xor (0x5B9 shl (i - 10))
            }
            return v and 0x3FF
        }

        fun offsetOf(block26: Int): Int = (block26 and 0x3FF) xor crc10(block26 ushr 10)

        fun blockIndexOf(block26: Int): Int {
            val off = offsetOf(block26)
            for (k in OFFSETS.indices) if (OFFSETS[k] == off) return OFFSET_IDX[k]
            return -1
        }

        fun matches(block26: Int, idx: Int): Boolean {
            val off = offsetOf(block26)
            return when (idx) {
                0 -> off == 0x0FC
                1 -> off == 0x198
                2 -> off == 0x168 || off == 0x350
                else -> off == 0x1B4
            }
        }

        /** RDS character set: the printable ASCII range is the same; anything else shown as a space. */
        fun rdsChar(c: Int): Char = if (c in 0x20..0x7E) c.toChar() else ' '
    }
}
