package io.github.carrisma1978.carpiradio

import android.util.Log
import io.github.carrisma1978.carpiradio.dab.DabNative
import io.github.carrisma1978.carpiradio.dab.DabStation
import io.github.carrisma1978.carpiradio.dsp.Fft
import io.github.carrisma1978.carpiradio.dsp.FmReceiver
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max

/**
 * Band scan and seek.
 *
 * Pass 1 (fast, ~15 s): the tuner hops across the band in 0.5 MHz steps with a fixed gain; an FFT
 * of each 1.44 MHz window gives the level of every 100 kHz channel. Each channel is seen in 2-3
 * windows at different offsets and the LOWEST reading is kept - this removes the mirror images an
 * RTL dongle produces. Candidates = local peaks at least 8 dB above the noise floor.
 *
 * Pass 2: each candidate is tuned normally (audio muted) to check the stereo pilot and read the
 * RDS name and the traffic (TP) flag.
 */
object Scanner {
    const val CHANNELS = (Presets.FM_MAX - Presets.FM_MIN) / Presets.STEP + 1   // 206
    private const val SCAN_GAIN = 280          // 28.0 dB fixed gain while measuring levels
    private const val CAND_DB = 8f             // full scan: peak above the noise floor
    private const val SEEK_DB = 10f            // seek: a bit stricter
    // Real stations on the bench show a pilot level of ~0.04; noise gives ~0.01 with spikes to
    // ~0.025, enough to flicker the playback "stereo" flag. Station checks use the average.
    private const val PILOT_STATION = 0.025f
    private const val KEEP_DB = 15f            // keep a peak with no pilot/RDS only if this strong
    /**
     * Build 43: a peak kept only for its level must also carry programme audio. Ratio of the
     * demodulated signal's low band (< ~4 kHz) to its very high band (second difference,
     * mostly 60-144 kHz). Simulated: station +3 dB (30 dB SNR), -4 dB (15 dB SNR), -10 dB
     * (8 dB SNR); no station -21 dB; unmodulated carrier -34 dB (FM noise rises with
     * frequency). See FmReceiver.audioRatioDb.
     */
    private const val AUDIO_MIN_DB = -12f
    private const val DAB_TRIES = 3
    private const val SPAN_HZ = 550_000        // channels used each side of the tuner centre
    private const val TAG = RadioEngine.TAG
    private const val DAB_RATE = 2_048_000     // DAB needs exactly 2.048 MS/s
    /** R820T gain steps in tenths of a dB (what rtl_tcp accepts). */
    private val R820T_GAINS = intArrayOf(0, 9, 14, 27, 37, 77, 87, 125, 144, 157, 166, 197, 207, 229,
        254, 280, 297, 328, 338, 364, 372, 386, 402, 421, 434, 439, 445, 480, 496)
    /** DAB gain control: start index (28.0 dB), remembered between channels. */
    @Volatile private var dabGainIdx = 15

    fun channelFreq(i: Int) = Presets.FM_MIN + i * Presets.STEP
    fun channelOf(hz: Int) = (hz - Presets.FM_MIN + Presets.STEP / 2) / Presets.STEP

    data class Station(val freqHz: Int, val level: Float, val stereo: Boolean, val tp: Boolean, val ps: String,
                       val audioDb: Float = 0f,   // audioDb: scan check only, not saved
                       val mark: Int = -1)        // signal mark 0-10 (saved separately, Presets.fmMark)

    /** Live scan picture for the graph. Kinds: 0 none, 1 candidate (checking), 2 mono, 3 stereo, 4 rejected. */
    class Picture {
        val level = FloatArray(CHANNELS) { Float.NaN }   // dB above the floor
        val kind = IntArray(CHANNELS)
        val name = arrayOfNulls<String>(CHANNELS)
        @Volatile var current = -1
        @Volatile var phase = ""
    }

    @Volatile var busy = false; private set
    @Volatile private var cancelled = false
    private var thread: Thread? = null

    /** Latest full-scan picture (also shown in the station list). */
    @Volatile var picture = Picture(); private set

    /** Signal marks per channel frequency from the last DAB scan (build 45). */
    @Volatile var lastDabMarks: Map<Int, Int> = emptyMap()

    /** Shown on screen while a weak DAB station is being tried again ("" otherwise). */
    @Volatile var retryText = ""

    fun cancel() { cancelled = true; if (DabNative.loaded) DabNative.cancel() }

    /** A DAB station is being started (or tried again): another choice may interrupt it. */
    @Volatile var dabStarting = false; private set
    /** Set by [interruptDabPlay]: the cancelled start leaves the radio in DAB mode for the next one. */
    @Volatile private var handover = false

    /**
     * Build 66: a preset / list / steering-wheel choice made while a DAB station is still
     * starting (e.g. weak: "trying again 2 of 3") cancels that start. [then] runs on a
     * background thread once it has stopped (≤ ~3 s). Returns false if nothing to interrupt.
     */
    fun interruptDabPlay(then: () -> Unit): Boolean {
        val t = thread
        if (!busy || !dabStarting || t == null) return false
        Log.i(TAG, "dab play interrupted by another choice")
        handover = true
        cancel()
        Thread({ t.join(6000); then() }, "CarPiRadio-interrupt").start()
        return true
    }

    // ------------------------------------------------------------------ full scan

    /**
     * @param onUpdate called (on the scan thread) whenever the picture changes
     * @param onDone   called (on the scan thread) with the stations found, or null if cancelled
     */
    fun fullScan(onUpdate: () -> Unit, onDone: (List<Station>?, Float) -> Unit) {
        if (busy || !RadioEngine.isRunning) return
        busy = true; cancelled = false
        val pic = Picture()
        picture = pic
        thread = Thread({
            val returnTo = RadioEngine.frequencyHz
            var result: List<Station>? = null
            var floor = 0f
            begin()
            try {
                // ---- pass 1: levels ----
                pic.phase = "Measuring signal levels…"
                val minDb = FloatArray(CHANNELS) { Float.MAX_VALUE }
                val spec = Spectrum()
                lastShape = null
                RadioEngine.setGain(SCAN_GAIN)
                RadioEngine.spectrumSink = spec::feed
                var centre = Presets.FM_MIN + SPAN_HZ    // 88.05 MHz: DC falls between channels
                while (centre - SPAN_HZ <= Presets.FM_MAX && !cancelled) {
                    val p = measureHop(spec, centre) ?: break
                    for (k in p.indices) {
                        val f = centre - SPAN_HZ + k * Presets.STEP
                        if (f < Presets.FM_MIN || f > Presets.FM_MAX) continue
                        val ch = channelOf(f)
                        if (p[k] < minDb[ch]) minDb[ch] = p[k]
                    }
                    floor = percentile(minDb.filter { it != Float.MAX_VALUE }, 0.2f)
                    for (ch in 0 until CHANNELS) if (minDb[ch] != Float.MAX_VALUE) pic.level[ch] = minDb[ch] - floor
                    pic.current = channelOf(centre)
                    onUpdate()
                    centre += 500_000
                }
                RadioEngine.spectrumSink = null
                RadioEngine.setGain(null)
                if (cancelled) return@Thread

                val cands = (0 until CHANNELS).filter { isPeak(pic.level, it, CAND_DB) }
                Log.i(TAG, "scan pass 1: floor=%.1f dB, %d candidates: %s, latency %d ms".format(
                    floor, cands.size, cands.joinToString { formatMhz(channelFreq(it)) }, latencyMs()))
                for (c in cands) pic.kind[c] = 1
                onUpdate()

                // ---- pass 2: pilot + RDS ----
                val found = ArrayList<Station>()
                RadioEngine.receiver.rdsOnly = true
                for ((n, ch) in cands.withIndex()) {
                    if (cancelled) break
                    pic.phase = "Reading station names ${n + 1} of ${cands.size}…"
                    pic.current = ch
                    onUpdate()
                    val st = probe(channelFreq(ch), pic.level[ch]) ?: break
                    if (st.stereo || st.ps.isNotBlank() || (st.level >= KEEP_DB && st.audioDb >= AUDIO_MIN_DB)) {
                        found.add(st)
                        pic.kind[ch] = if (st.stereo) 3 else 2
                        pic.name[ch] = st.ps.trim().ifEmpty { null }
                    } else {
                        pic.kind[ch] = 4
                    }
                    if (RadioEngine.detailedLog) Log.i(TAG, "scan %s: level=%.1f stereo=%b tp=%b ps='%s' audio=%.1f dB -> %s".format(
                        formatMhz(st.freqHz), st.level, st.stereo, st.tp, st.ps, st.audioDb,
                        if (pic.kind[ch] == 4) "rejected" else "kept"))
                    onUpdate()
                }
                if (!cancelled) result = found
            } catch (e: Exception) {
                Log.e(TAG, "scan failed", e)
            } finally {
                RadioEngine.spectrumSink = null
                RadioEngine.setGain(null)
                RadioEngine.receiver.rdsOnly = false
                if (RadioEngine.isRunning) RadioEngine.tune(returnTo)
                pic.current = -1
                pic.phase = if (result != null) "Found ${result.size} stations" else "Scan cancelled"
                end()
                onUpdate()
                onDone(result, floor)
            }
        }, "CarPiRadio-scan").apply { start() }
    }

    // ------------------------------------------------------------------ DAB scan

    /**
     * DAB scan: checks every Band III channel (5A..13F) with the welle.io decoder.
     * The raw IQ goes to the decoder through spectrumSink at 2.048 MS/s.
     * @param onProgress called (on the scan thread) with a progress line
     * @param onDone     called (on the scan thread) with the audio services found, or null if cancelled
     */
    fun dabScan(onProgress: (String) -> Unit, onDone: (List<DabStation>?) -> Unit) {
        if (busy || !RadioEngine.isRunning || !DabNative.loaded) return
        busy = true; cancelled = false
        thread = Thread({
            val returnTo = RadioEngine.frequencyHz
            var result: List<DabStation>? = null
            begin()
            try {
                val names = DabNative.channelNames().split(" ")
                val found = ArrayList<DabStation>()
                val marks = HashMap<Int, Int>()
                var ensembles = 0
                Log.i(TAG, "dab scan begin: ${names.size} channels")
                RadioEngine.setSampleRate(DAB_RATE)
                RadioEngine.setGain(null)
                RadioEngine.spectrumSink = { raw, len -> DabNative.push(raw, len) }
                val t0 = System.currentTimeMillis()
                for ((n, ch) in names.withIndex()) {
                    if (cancelled) break
                    val hz = DabNative.channelFrequency(ch)
                    onProgress("Channel $ch (${n + 1} of ${names.size}), ${found.size} stations found…")
                    RadioEngine.tuneRaw(hz)
                    // Build 42: no separate wait here; dabSetGain waits for the old
                    // channel's buffered samples before its first measurement (saves ~1 s a channel).
                    dabSetGain(ch)
                    if (cancelled) break
                    val ts = System.currentTimeMillis()
                    val parts = DabNative.scanChannel(hz).split(";;", limit = 3)
                    val diag = parts[0]
                    val r = parts.getOrElse(1) { "" }
                    val ensemble = Regex("ensemble '([^']*)'").find(r)?.groupValues?.get(1) ?: ""
                    val services = parts.getOrElse(2) { "" }.lines().mapNotNull { line ->
                        val t = line.split("\t", limit = 2)
                        if (t.size < 2 || t[1].isBlank()) null
                        else t[0].toIntOrNull(16)?.let { DabStation(ch, hz, it, t[1], ensemble.ifBlank { ch }) }
                    }
                    val took = System.currentTimeMillis() - ts
                    if (cancelled) break
                    if (r.isEmpty()) {
                        if (RadioEngine.detailedLog) Log.i(TAG, "dab scan %s %.3f: no ensemble (%d ms) [%s]".format(ch, hz / 1e6, took, diag))
                    } else {
                        val m = Regex("snr (-?[0-9.]+) fib (\\d+)/(\\d+)").find(r)
                        val mark = if (m == null) -1 else SignalMarks.dab(m.groupValues[1].toFloat(),
                            m.groupValues[2].toInt(), m.groupValues[3].toInt())
                        marks[hz] = mark
                        Log.i(TAG, "dab scan %s %.3f: %s (%d ms) [%s] mark %d/10".format(ch, hz / 1e6, r, took, diag, mark))
                        ensembles++
                        found.addAll(services)
                    }
                }
                if (!cancelled) {
                    result = found
                    lastDabMarks = marks
                    found.sortBy { it.name.lowercase() }
                    Log.i(TAG, "dab scan end: $ensembles ensembles, ${found.size} audio services in ${(System.currentTimeMillis() - t0) / 1000} s")
                } else Log.i(TAG, "dab scan cancelled")
            } catch (e: Exception) {
                Log.e(TAG, "dab scan failed", e)
            } finally {
                RadioEngine.spectrumSink = null
                RadioEngine.setSampleRate(FmReceiver.IN_RATE)
                RadioEngine.setGain(null)
                if (RadioEngine.isRunning) RadioEngine.tune(returnTo)
                end()
                onDone(result)
            }
        }, "CarPiRadio-dabscan").apply { start() }
    }

    /**
     * DAB step 3: play [st]. Tunes the channel at 2.048 MS/s, sets the gain, then
     * hands the read loop over to the DAB decoder (RadioEngine.enterDab).
     * @param onDone called (on a worker thread) with null on success, else the reason
     */
    /** Plain words for a DAB start failure (the technical reason stays in the log);
     *  null = say nothing (cancelled because another station was chosen). */
    fun dabFailText(st: DabStation, err: String): String? = when {
        err == "cancelled" -> null
        err.startsWith("no signal, back to ") -> "${st.name}: signal too weak, back to ${err.removePrefix("no signal, back to ")}"
        "not found" in err || "no audio" in err -> "${st.name}: signal too weak"
        else -> "${st.name} could not start ($err)"
    }

    fun dabPlay(st: DabStation, onDone: (String?) -> Unit) {
        if (busy || !RadioEngine.isRunning || !DabNative.loaded) return
        busy = true; cancelled = false; handover = false; dabStarting = true
        thread = Thread({
            var err: String? = "cancelled"
            var wentBack = false
            try {
                val from = RadioEngine.dabStation
                Log.i(TAG, "dab play ${st.name} (${st.channel} ${Integer.toHexString(st.sid)})" +
                    if (from != null) " from ${from.name} (${from.channel})" else "")
                if (from != null) RadioEngine.switchDab(st)          // stay in DAB mode
                else RadioEngine.setSampleRate(DAB_RATE)
                RadioEngine.spectrumSink = { raw, len -> DabNative.push(raw, len) }
                if (from == null || from.freqHz != st.freqHz) {
                    RadioEngine.tuneRaw(st.freqHz)
                    Thread.sleep(retuneHoldMs())
                    dabSetGain(st.channel)
                }                                                    // same ensemble: tuner and gain stay
                RadioEngine.spectrumSink = null
                if (!cancelled) {
                    RadioEngine.enterDab(st)
                    // Build 43: a weak station gets up to DAB_TRIES attempts (each up to 15 s
                    // for the service) with a fresh gain check in between, instead of one.
                    for (attempt in 1..DAB_TRIES) {
                        if (attempt > 1) {
                            retryText = "Weak signal: trying ${st.name} again ($attempt of $DAB_TRIES)…"
                            RadioEngine.notifyListeners()
                            Log.i(TAG, "dab play ${st.name}: try $attempt of $DAB_TRIES")
                            dabSetGain(st.channel)     // the read loop keeps feeding IQ in DAB mode
                            if (cancelled) { err = "cancelled"; break }
                        }
                        val t0 = System.currentTimeMillis()
                        err = DabNative.play(st.freqHz, st.sid).ifEmpty { null }
                        Log.i(TAG, "dab play ${st.name}: ${err ?: "started"} (${System.currentTimeMillis() - t0} ms)" +
                            if (attempt > 1) " [try $attempt]" else "")
                        if (err == null || cancelled) break
                    }
                    if (err != null && cancelled) err = "cancelled"
                    // Build 46: a DAB station that can't be found no longer drops the radio
                    // to FM when another DAB station was playing: go back to that one.
                    if (err != null && !cancelled && from != null && from != st) {
                        Log.i(TAG, "dab play ${st.name} failed ($err): back to ${from.name}")
                        retryText = "${st.name}: signal too weak. Back to ${from.name}…"
                        RadioEngine.notifyListeners()
                        RadioEngine.switchDab(from)
                        if (from.freqHz != st.freqHz) {
                            RadioEngine.tuneRaw(from.freqHz)
                            dabSetGain(from.channel)          // waits for the old samples itself
                        }
                        RadioEngine.enterDab(from)
                        val back = DabNative.play(from.freqHz, from.sid).ifEmpty { null }
                        Log.i(TAG, "dab play ${from.name} (back): ${back ?: "started"}")
                        if (back == null) { wentBack = true; err = "no signal, back to ${from.name}" }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "dab play failed", e)
                err = e.message ?: "error"
            } finally {
                RadioEngine.spectrumSink = null
                retryText = ""
                dabStarting = false
                busy = false
                // Interrupted by another choice after the hand-over: stay in DAB mode, the
                // next start follows (switchDab). Before it: back to FM as usual.
                if (err != null && !wentBack && !(handover && RadioEngine.dabStation != null)) {
                    if (RadioEngine.dabStation != null) RadioEngine.leaveDab()
                    else if (RadioEngine.isRunning) {         // failed before the hand-over
                        RadioEngine.setSampleRate(FmReceiver.IN_RATE)
                        RadioEngine.setGain(null)
                        RadioEngine.tune(RadioEngine.frequencyHz)
                    }
                }
                onDone(err)
            }
        }, "CarPiRadio-dabplay").apply { start() }
    }

    /**
     * DAB gain control (the tuner's own auto gain overloads the ADC on DAB:
     * build 18 measured 20-74% clipped samples). Steps the manual gain down until
     * almost nothing clips, or up while the level is very low, but never back up
     * after stepping down. welle.io does the same with its software AGC.
     */
    /**
     * Manual tuner gain for DAB, aiming at the level welle.io's software AGC uses:
     * complex rms 0.25-0.40 of full scale with at most 0.1% of samples clipped.
     * (Build 23/24 played at rms ~0.17 and sounded "underwater"; welle.io was clean.)
     */
    private fun dabSetGain(ch: String) {
        var idx = dabGainIdx
        var wentDown = false
        val start = idx
        var rms = 0f; var clip = 0f
        var settled = false
        val last = R820T_GAINS.size - 1
        for (step in 0 until 10) {
            if (cancelled) return
            RadioEngine.setGain(R820T_GAINS[idx])
            Thread.sleep(retuneHoldMs())
            val m = DabNative.measure(150)
            rms = m[0]; clip = m[1]
            if (clip > 0.001f && idx > 0) {
                idx = maxOf(0, idx - if (clip > 0.05f) 4 else 1); wentDown = true
            } else if (rms > 0.40f && idx > 0) {
                idx--; wentDown = true
            } else if (rms < 0.25f && !wentDown && idx < last) {
                // jump towards rms 0.30 in one go (gain table in tenths of a dB)
                val want = R820T_GAINS[idx] + 200 * Math.log10(0.30 / maxOf(rms, 0.01f))
                var next = idx + 1
                while (next < last && R820T_GAINS[next + 1] <= want) next++
                idx = next
            } else { settled = true; break }
        }
        dabGainIdx = idx
        if (!settled) { RadioEngine.setGain(R820T_GAINS[idx]); Thread.sleep(retuneHoldMs()) }
        if (RadioEngine.detailedLog) Log.i(TAG, "dab gain %s: %.1f -> %.1f dB, rms %.3f clip %.2f%%%s".format(
            ch, R820T_GAINS[start] / 10f, R820T_GAINS[idx] / 10f, rms, clip * 100, if (settled) "" else " (not settled)"))
    }

    // ------------------------------------------------------------------ seek

    /**
     * Seek to the next station up (dir=+1) or down (dir=-1).
     * [floorDb] = noise floor from the last full scan, or null to estimate it from each window.
     * @param onDone called (on the scan thread) with the new frequency, or null if nothing found
     */
    fun seek(dir: Int, floorDb: Float?, onDone: (Int?) -> Unit) {
        if (busy || !RadioEngine.isRunning) return
        busy = true; cancelled = false
        thread = Thread({
            val start = RadioEngine.frequencyHz
            var found: Int? = null
            begin()
            try {
                val spec = Spectrum()
                lastShape = null
                RadioEngine.setGain(SCAN_GAIN)
                RadioEngine.spectrumSink = spec::feed
                var from = start
                var covered = 0
                val bandWidth = Presets.FM_MAX - Presets.FM_MIN + Presets.STEP
                search@ while (covered <= bandWidth && !cancelled) {
                    // window of 12 channels starting at `from`; only the 10 inner ones are judged
                    // (they have a neighbour on both sides), then the window moves on 10 channels
                    val centre = from + dir * SPAN_HZ
                    val p = measureHop(spec, centre) ?: break
                    val floor = floorDb ?: percentile(p.toList(), 0.25f)
                    val inner = if (dir > 0) 1..p.size - 2 else (p.size - 2) downTo 1
                    for (k in inner) {
                        val f = centre - SPAN_HZ + k * Presets.STEP
                        if (f < Presets.FM_MIN || f > Presets.FM_MAX || f == start) continue
                        if ((f - start) * dir <= 0 && covered == 0) continue
                        if (p[k] - floor >= SEEK_DB && p[k] >= p[k - 1] && p[k] >= p[k + 1]) {
                            // confirm from a different window position (rules out mirror images)
                            val c2 = f + 250_000 * dir
                            val p2 = measureHop(spec, c2) ?: break@search
                            val k2 = (f - (c2 - SPAN_HZ)) / Presets.STEP
                            if (p2[k2] - floor >= SEEK_DB) {
                                // listen before stopping: noise bursts can pass the level test
                                val level = minOf(p[k], p2[k2]) - floor
                                val ok = verifyStation(f, level) ?: break@search
                                if (ok) { found = f; break@search }
                                RadioEngine.setGain(SCAN_GAIN)
                                RadioEngine.spectrumSink = spec::feed
                                lastShape = null
                            }
                        }
                    }
                    from += dir * 10 * Presets.STEP
                    covered += 10 * Presets.STEP
                    if (dir > 0 && from > Presets.FM_MAX) from = Presets.FM_MIN - Presets.STEP
                    if (dir < 0 && from < Presets.FM_MIN) from = Presets.FM_MAX + Presets.STEP
                }
            } catch (e: Exception) {
                Log.e(TAG, "seek failed", e)
            } finally {
                RadioEngine.spectrumSink = null
                RadioEngine.setGain(null)
                RadioEngine.receiver.rdsOnly = false
                if (RadioEngine.isRunning) RadioEngine.tune(found ?: start)
                Log.i(TAG, "seek ${if (dir > 0) "up" else "down"} from ${formatMhz(start)}: ${found?.let { formatMhz(it) } ?: "nothing found"} (latency ${latencyMs()} ms)")
                end()
                onDone(found)
            }
        }, "CarPiRadio-seek").apply { start() }
    }

    // ------------------------------------------------------------------ helpers

    private var wasMuted = false

    private fun begin() {
        if (RadioEngine.detailedLog) Log.i(TAG, "scanner begin (busy)")
        RadioEngine.leaveDab()
        wasMuted = RadioEngine.muted
        RadioEngine.scanning = true
        RadioEngine.setMuted(true)
    }

    private fun end() {
        RadioEngine.scanning = false
        RadioEngine.setMuted(wasMuted)
        busy = false
        if (RadioEngine.detailedLog) Log.i(TAG, "scanner end (not busy)")
    }

    private fun isPeak(lv: FloatArray, i: Int, minDb: Float): Boolean {
        val v = lv[i]
        if (v.isNaN() || v < minDb) return false
        for (d in -2..2) {
            if (d == 0) continue
            val j = i + d
            if (j < 0 || j >= lv.size || lv[j].isNaN()) continue
            // ties: the lower channel wins
            if (lv[j] > v || (lv[j] == v && j < i)) return false
        }
        return true
    }

    private fun percentile(v: List<Float>, p: Float): Float {
        if (v.isEmpty()) return 0f
        val s = v.sorted()
        return s[((s.size - 1) * p).toInt()]
    }

    // ---- waiting for fresh samples after a retune ----

    private val latencies = ArrayList<Int>()   // blocks (20 ms) until the spectrum changed
    private fun latencyMs() = if (latencies.isEmpty()) -1 else latencies.sorted()[latencies.size / 2] * 20

    /** How long to ignore RDS after a retune: learned driver latency + margin, or 1 s until learned. */
    fun retuneHoldMs(): Long = learnedLatencyMs.let { if (it < 0) 1000L else it + 200L }
    @Volatile private var learnedLatencyMs = -1   // copy for other threads (latencies is scan-thread only)

    /** Waits for [n] more 20 ms blocks. Returns false if cancelled or the radio stopped. */
    private fun waitBlocks(n: Int): Boolean {
        val target = RadioEngine.blockCount + n
        while (RadioEngine.blockCount < target) {
            if (cancelled || !RadioEngine.isRunning) return false
            Thread.sleep(5)
        }
        return !cancelled
    }

    private var lastShape: FloatArray? = null

    /**
     * Retunes to [centreHz] and returns the level (dB) of the 12 channels from centre-550 kHz to
     * centre+550 kHz, or null if cancelled.
     */
    private fun measureHop(spec: Spectrum, centreHz: Int): FloatArray? {
        RadioEngine.tuneRaw(centreHz)
        val learned = latencies.size >= 3
        if (learned) {
            val med = latencies.sorted()[latencies.size / 2]
            if (!waitBlocks(max(med * 3 / 2, 5) + 2)) return null
        } else {
            // until we know the driver's buffering delay: wait for the spectrum to change
            val old = lastShape
            var waited = 0
            if (old == null) {
                // first window: nothing to compare with yet, so allow a generous 0.5 s
                if (!waitBlocks(25)) return null
            } else while (true) {
                spec.reset()
                if (!waitBlocks(3)) return null
                waited += 3
                val shape = spec.shape()
                if (shapeDiff(old, shape) > 1.5f) { latencies.add(waited); learnedLatencyMs = latencyMs(); break }
                if (waited >= 75) break     // 1.5 s: both windows are probably just noise
            }
            if (!waitBlocks(2)) return null
        }
        spec.reset()
        if (!waitBlocks(6)) return null           // 120 ms of averaging
        lastShape = spec.shape()
        return FloatArray(2 * SPAN_HZ / Presets.STEP + 1) { k ->
            spec.channelDb(-SPAN_HZ + k * Presets.STEP)
        }
    }

    private fun shapeDiff(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += abs(a[i] - b[i])
        return s / a.size
    }

    /**
     * Seek check: tunes the FM receiver to [hz] (muted) for up to ~1 s. A station is accepted if a
     * stereo pilot is heard, or if its level ([levelDb] above the floor) is at least [KEEP_DB].
     * Returns null if cancelled.
     */
    private fun verifyStation(hz: Int, levelDb: Float): Boolean? {
        val rx = RadioEngine.receiver
        RadioEngine.spectrumSink = null
        RadioEngine.setGain(null)
        rx.rdsOnly = true
        RadioEngine.tune(hz)
        val settle = if (latencies.isEmpty()) 15 else latencies.sorted()[latencies.size / 2] * 3 / 2 + 3
        if (!waitBlocks(settle)) return null
        rx.resetStation()
        val a0 = rx.audioSnapshot()
        var pilotSum = 0f
        var checks = 0
        while (checks < 10) {                     // 10 x 100 ms
            if (!waitBlocks(5)) return null
            pilotSum += rx.pilotLevel; checks++
        }
        rx.rdsOnly = false
        val pilot = pilotSum / checks
        val stereo = pilot >= PILOT_STATION
        val audio = rx.audioRatioDb(a0)
        val ok = stereo || (levelDb >= KEEP_DB && audio >= AUDIO_MIN_DB)
        if (RadioEngine.detailedLog) Log.i(TAG, "seek check %s: level=%.1f dB pilot=%.3f audio=%.1f dB stereo=%b -> %s".format(
            formatMhz(hz), levelDb, pilot, audio, stereo, if (ok) "station" else "skipped"))
        return ok
    }

    /** Tunes the FM receiver to [hz] (muted, RDS-only) and checks pilot, RDS name and TP flag. */
    private fun probe(hz: Int, level: Float): Station? {
        val rx = RadioEngine.receiver
        RadioEngine.tune(hz)
        val settle = if (latencies.isEmpty()) 15 else latencies.sorted()[latencies.size / 2] * 3 / 2 + 3
        if (!waitBlocks(settle)) return null
        rx.resetStation()
        val a0 = rx.audioSnapshot()
        var pilotSum = 0f
        var blocks = 0
        // up to 1.5 s to find a pilot or RDS; if RDS is there, up to 6 s more for the name
        while (true) {
            if (!waitBlocks(5)) return null
            blocks += 5
            pilotSum += rx.pilotLevel
            val haveRds = rx.rds.synced || rx.rds.pi >= 0
            if (rx.rds.ps.isNotBlank()) break
            if (blocks >= 75 && !haveRds) break
            if (blocks >= 375) break
        }
        val pilot = pilotSum / (blocks / 5)
        val audio = rx.audioRatioDb(a0)
        val snr = rx.snrDb(a0)
        val mark = SignalMarks.fm(snr)
        if (RadioEngine.detailedLog) Log.i(TAG, "probe %s: pilot=%.3f audio=%.1f dB snr=%.1f dB mark %d/10".format(formatMhz(hz), pilot, audio, snr, mark))
        return Station(hz, level, pilot >= PILOT_STATION, rx.rds.tp, rx.rds.ps.trim(), audio, mark)
    }

    /** Averaged power spectrum of the raw IQ (fed on the DSP thread). */
    private class Spectrum {
        val n = 2048
        private val fft = Fft(n)
        private val win = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
        private val re = FloatArray(n)
        private val im = FloatArray(n)
        private val acc = DoubleArray(n)
        private var frames = 0
        private val binHz = 1_440_000.0 / n

        fun feed(raw: ByteArray, len: Int) {
            val nSamp = len / 2
            val count = 4
            val spacing = (nSamp - n) / (count - 1)
            for (f in 0 until count) {
                val s0 = f * spacing
                for (k in 0 until n) {
                    val j = 2 * (s0 + k)
                    re[k] = ((raw[j].toInt() and 0xFF) - 127.5f) * win[k]
                    im[k] = ((raw[j + 1].toInt() and 0xFF) - 127.5f) * win[k]
                }
                fft.transform(re, im)
                synchronized(this) {
                    for (k in 0 until n) acc[k] += (re[k] * re[k] + im[k] * im[k]).toDouble()
                    frames++
                }
            }
        }

        fun reset() = synchronized(this) { java.util.Arrays.fill(acc, 0.0); frames = 0 }

        /** 64 coarse bands in dB - used to see when the samples come from the new frequency. */
        fun shape(): FloatArray = synchronized(this) {
            val out = FloatArray(64)
            val w = n / 64
            for (b in 0 until 64) {
                var s = 0.0
                for (k in b * w until (b + 1) * w) s += acc[k]
                out[b] = (10 * log10(s / max(frames, 1) + 1e-9)).toFloat()
            }
            out
        }

        /** Power (dB) within +/-75 kHz of [offsetHz] from the tuner centre, ignoring the DC spike. */
        fun channelDb(offsetHz: Int): Float = synchronized(this) {
            val c = Math.round(offsetHz / binHz).toInt()
            val half = (75_000 / binHz).toInt()
            var s = 0.0
            for (b in c - half..c + half) {
                if (abs(b) <= 7) continue
                s += acc[((b % n) + n) % n]
            }
            (10 * log10(s / max(frames, 1) + 1e-9)).toFloat()
        }
    }
}
