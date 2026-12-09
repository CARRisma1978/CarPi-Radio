package io.github.carrisma1978.carpiradio.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Windowed-sinc FIR design. */
object FilterDesign {
    fun lowPass(numTaps: Int, cutoffHz: Double, sampleRate: Double, blackman: Boolean = true): FloatArray {
        val m = numTaps - 1
        val fc = cutoffHz / sampleRate
        val tmp = DoubleArray(numTaps)
        var sum = 0.0
        for (n in 0 until numTaps) {
            val x = n - m / 2.0
            val sinc = if (x == 0.0) 2.0 * fc else sin(2.0 * PI * fc * x) / (PI * x)
            val w = if (blackman) {
                0.42 - 0.5 * cos(2.0 * PI * n / m) + 0.08 * cos(4.0 * PI * n / m)
            } else {
                0.54 - 0.46 * cos(2.0 * PI * n / m)
            }
            tmp[n] = sinc * w
            sum += tmp[n]
        }
        return FloatArray(numTaps) { (tmp[it] / sum).toFloat() }
    }
}

/**
 * Streaming FIR filter with integer decimation. Keeps its own history between calls,
 * so it can be fed blocks of any size. Taps are symmetric (linear phase).
 */
class DecimatingFir(private val taps: FloatArray, private val decim: Int) {
    private val n = taps.size
    private var buf = FloatArray(n - 1 + 8192)
    private var phase = 0

    fun process(input: FloatArray, inOff: Int, count: Int, out: FloatArray, outOff: Int): Int {
        if (buf.size < n - 1 + count) buf = buf.copyOf(n - 1 + count)
        System.arraycopy(input, inOff, buf, n - 1, count)
        val t = taps
        val b = buf
        var produced = 0
        var i = phase
        while (i < count) {
            var acc = 0f
            var k = 0
            while (k < n) {
                acc += b[i + k] * t[k]
                k++
            }
            out[outOff + produced] = acc
            produced++
            i += decim
        }
        phase = i - count
        System.arraycopy(buf, count, buf, 0, n - 1)
        return produced
    }

    fun reset() {
        java.util.Arrays.fill(buf, 0f)
        phase = 0
    }
}

/** Sine/cosine lookup with phase given in cycles (any value; wrapped). */
object Trig {
    private const val BITS = 12
    private const val SIZE = 1 shl BITS
    private const val MASK = SIZE - 1
    private val table = FloatArray(SIZE) { sin(2.0 * PI * it / SIZE).toFloat() }

    fun sinC(cycles: Double): Float {
        val idx = (cycles * SIZE).toLong().toInt() and MASK
        return table[idx]
    }

    fun cosC(cycles: Double): Float = sinC(cycles + 0.25)

    /** Fast atan2 approximation (max error ~0.0015 rad), result in radians. */
    fun fastAtan2(y: Float, x: Float): Float {
        if (x == 0f && y == 0f) return 0f
        val ax = kotlin.math.abs(x)
        val ay = kotlin.math.abs(y)
        val a = if (ax > ay) ay / ax else ax / ay
        val s = a * a
        var r = ((-0.0464964749f * s + 0.15931422f) * s - 0.327622764f) * s * a + a
        if (ay > ax) r = 1.57079637f - r
        if (x < 0f) r = 3.14159274f - r
        if (y < 0f) r = -r
        return r
    }
}
