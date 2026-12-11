package io.github.carrisma1978.carpiradio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import io.github.carrisma1978.carpiradio.dab.DabNative
import io.github.carrisma1978.carpiradio.dab.DabStation
import io.github.carrisma1978.carpiradio.dsp.FmReceiver
import io.github.carrisma1978.carpiradio.sdr.UsbSdr
import io.github.carrisma1978.carpiradio.sdr.UsbSdrNative
import android.content.Context
import android.hardware.usb.UsbDeviceConnection
import java.io.IOException

/**
 * Opens the dongle with the built-in driver (libcarpisdr), runs the FM receiver or
 * feeds the DAB decoder with the IQ stream, and plays the audio.
 */
object RadioEngine {
    const val TAG = "CarPiRadio"
    private const val START_SILENCE_MS = 1000L

    enum class State { STOPPED, CONNECTING, PLAYING, PAUSED, ERROR }

    @Volatile var state = State.STOPPED; private set
    @Volatile var error: String = ""; private set
    @Volatile var frequencyHz = 97_700_000; private set
    @Volatile var tunerName = ""; private set
    /** Time spent processing / real time (1.0 = can't keep up). */
    @Volatile var cpuLoad = 0f; private set

    val receiver = FmReceiver()
    /** Build 57: automatic volume levelling (FM and DAB to the same loudness). */
    val leveller = io.github.carrisma1978.carpiradio.dsp.Leveller()
    private var thread: Thread? = null
    @Volatile private var running = false
    /** Set by RadioService / MainActivity: needed to open the USB dongle. */
    @Volatile var appContext: Context? = null
    @Volatile private var usbConn: UsbDeviceConnection? = null
    @Volatile private var paused = false
    @Volatile private var duck = false
    /** Silences the audio without pausing (scan, TA standby). */
    @Volatile var muted = false; private set
    /** Audio stays silent until this time (System.nanoTime): hides the burst of noise
     *  while the tuner settles at start-up and the old station's buffered samples after a retune. */
    @Volatile private var audioHoldUntilNs = 0L
    /** Set by RadioService: muted and waiting for a traffic announcement. */
    @Volatile var standby = false
    /** Set by RadioService: a traffic announcement is playing over another app. */
    @Volatile var taActive = false
    /** Set by Scanner while scanning or seeking. */
    @Volatile var scanning = false
    /** When set, raw IQ blocks go here instead of the FM receiver (wideband scan). */
    @Volatile var spectrumSink: ((ByteArray, Int) -> Unit)? = null
    /** DAB station playing (or starting), null in FM mode. */
    @Volatile var dabStation: DabStation? = null; private set
    /** DAB station supports traffic announcements (FIG 0/18 ASu flags) - the DAB "TP". */
    @Volatile var dabTp = false; private set
    /** DAB traffic announcement on now (FIG 0/19) - the DAB "TA". */
    @Volatile var dabTa = false; private set
    /** Subchannel carrying the announcement (-1 = unknown / own). */
    @Volatile var dabTaSubCh = -1; private set
    /** Options > Detailed log: the status line every 5 s instead of a summary every 30 s,
     *  plus the scan / gain / probe details. */
    @Volatile var detailedLog = false
    private const val ANN_TRAFFIC = 0x0003       // ASu/ASw b0 alarm, b1 road traffic flash
    /** DAB mode: the read loop feeds IQ to the DAB decoder and plays its audio. */
    @Volatile private var dabPlaying = false
    private val dabPcm = ShortArray(4800)          // 50 ms of 48 kHz stereo
    /** DAB audio thread: drains the decoder into the AudioTrack, paced by the track,
     *  so a blocking track.write never holds up the IQ read loop. */
    @Volatile private var dabAudio: Thread? = null
    @Volatile private var trackPaused = false
    @Volatile private var audioTrack: AudioTrack? = null

    /** Counts 20 ms IQ blocks received - used to wait for fresh samples after retuning. */
    @Volatile var blockCount = 0L; private set

    /** Listeners are called on the radio thread - post to the UI thread yourself. */
    val listeners = mutableListOf<() -> Unit>()

    private var audioMark = DoubleArray(4)   // FM log line: audio check over the last 5 s

    // ---- Build 45: live signal mark (0-10) for the station playing, updated every second ----
    /** Mark of the station playing, -1 = not known yet (just tuned, scanning, stopped). */
    @Volatile var liveMark = -1; private set
    /** The SNR behind [liveMark] (dB), for the log. */
    @Volatile var liveSnr = Float.NaN; private set
    private val fmMarks = ArrayDeque<DoubleArray>()   // FmReceiver snapshots, 1 s apart (last 3 s)
    private val dabMarks = ArrayDeque<IntArray>()     // DabNative.fibCounts, 1 s apart (last 5 s)
    @Volatile private var markReset = true

    /** Forget the measurement (new station): the bar disappears until it is measured again. */
    fun resetLiveMark() { markReset = true; liveMark = -1; liveSnr = Float.NaN; leveller.stationChanged() }

    private fun updateLiveMark(scanSink: Boolean) {
        if (markReset) { fmMarks.clear(); dabMarks.clear(); markReset = false }
        if (scanSink || Scanner.busy || paused) { liveMark = -1; fmMarks.clear(); dabMarks.clear(); return }
        if (dabPlaying && dabStation != null) {
            fmMarks.clear()
            val c = DabNative.fibCounts()
            val first = dabMarks.firstOrNull()
            if (first != null && (c[0] < first[0] || c[1] < first[1])) dabMarks.clear()   // counters cleared
            dabMarks.addLast(c)
            while (dabMarks.size > 6) dabMarks.removeFirst()
            val o = dabMarks.first()
            val ok = c[0] - o[0]; val bad = c[1] - o[1]
            if (dabMarks.size >= 3 && ok + bad >= 100) {      // >= 2 s of FIBs
                liveSnr = c[2] / 10f
                liveMark = SignalMarks.dab(liveSnr, ok, bad)
            }
        } else if (dabStation == null && !dabPlaying) {
            dabMarks.clear()
            fmMarks.addLast(receiver.audioSnapshot())
            while (fmMarks.size > 4) fmMarks.removeFirst()
            if (fmMarks.size >= 3) {                          // >= 2 s
                liveSnr = receiver.snrDb(fmMarks.first())
                liveMark = SignalMarks.fm(liveSnr)
            }
        } else liveMark = -1
    }

    fun notifyListeners() {
        synchronized(listeners) { listeners.toList() }.forEach {
            try { it() } catch (e: Exception) { Log.w(TAG, "listener", e) }
        }
    }

    init {
        receiver.rds.onChange = { notifyListeners() }
    }

    val isRunning get() = running

    fun start(freqHz: Int) {
        if (running) { if (freqHz != frequencyHz) tune(freqHz); return }
        frequencyHz = freqHz
        running = true
        paused = false
        state = State.CONNECTING
        error = ""
        notifyListeners()
        thread = Thread({ runLoop() }, "CarPiRadio-DSP").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        running = false
        if (dabPlaying || dabStation != null) {
            dabPlaying = false; dabStation = null
            dabAudio?.let { it.join(1000); dabAudio = null }
            DabNative.stopPlay()
        }
        spectrumSink = null
        standby = false; taActive = false; muted = false; scanning = false
        receiver.rdsOnly = false
        if (usbConn != null) UsbSdrNative.close()   // wakes the read loop; releases the dongle
        thread?.join(2000)
        thread = null
        state = State.STOPPED
        notifyListeners()
    }

    fun setPaused(p: Boolean) {
        paused = p
        if (state == State.PLAYING || state == State.PAUSED) {
            state = if (p) State.PAUSED else State.PLAYING
        }
        notifyListeners()
    }

    fun setMuted(m: Boolean) {
        muted = m
        notifyListeners()
    }

    /** Sample rate (FM uses FmReceiver.IN_RATE, DAB 2.048 MS/s). */
    fun setSampleRate(hz: Int) = sendCommand(0x02, hz)

    /** Tune the hardware directly (no FM offset) - used by the wideband scan. */
    fun tuneRaw(centreHz: Int) = sendCommand(0x01, centreHz)

    /** Fixed tuner gain in tenths of a dB (scan needs comparable levels), or auto when null. */
    fun setGain(tenthsDb: Int?) {
        if (tenthsDb == null) {
            sendCommand(0x03, 0)
        } else {
            sendCommand(0x03, 1)
            sendCommand(0x04, tenthsDb)
        }
    }

    fun setDuck(d: Boolean) {
        duck = d
        leveller.frozen = d
        receiver.volume = if (d) 0.3f else 1.0f
    }

    /** Called by Scanner.dabPlay once tuner and gain are set: the loop starts feeding the decoder. */
    fun enterDab(st: DabStation) {
        resetLiveMark()
        receiver.resetStation()
        dabStation = st
        dabPlaying = true
        audioHoldUntilNs = 0
        DabNative.audioStats()          // starts the audio / IQ rate counts from now (log)
        if (dabAudio == null) dabAudio = Thread({ dabAudioLoop() }, "CarPiRadio-dab-audio").also { it.start() }
        notifyListeners()
    }

    private fun dabAudioLoop() {
        try {
            while (running && dabPlaying) {
                val t = audioTrack ?: break
                if (paused || muted) {
                    if (!trackPaused) { t.pause(); t.flush(); trackPaused = true }
                    DabNative.readAudio(dabPcm, 0f)          // keep the decoder buffer drained
                    Thread.sleep(20)
                    continue
                }
                val n = DabNative.readAudio(dabPcm, receiver.volume)
                if (n > 0) {
                    if (trackPaused) { t.play(); trackPaused = false }
                    leveller.process(dabPcm, n)
                    t.write(dabPcm, 0, n)                    // blocks until the track has room
                } else Thread.sleep(10)
            }
        } catch (e: Exception) {
            Log.w(TAG, "dab audio", e)
        }
    }

    /**
     * DAB to DAB (preset or list): stops the decoder but stays in DAB mode (2.048 MS/s,
     * manual gain, IQ still going to the decoder), so the FM station never plays or shows
     * in between (build 36 retuned FM for ~2 s on every switch).
     */
    fun switchDab(next: DabStation) {
        resetLiveMark()
        val same = dabStation?.freqHz == next.freqHz
        Log.i(TAG, "switch DAB ${dabStation?.name} -> ${next.name}${if (same) " (same ensemble)" else ""}")
        dabPlaying = false
        dabAudio?.let { it.join(1000); dabAudio = null }
        if (!same) DabNative.stopPlay()       // same ensemble: play() keeps the receiver
        dabStation = next
        notifyListeners()
    }

    /** Every 0.5 s in DAB: announcement state + pictures. */
    private fun pollDab(st: DabStation) {
        val a = DabNative.announcements()
        val tp = (a[0] and ANN_TRAFFIC) != 0
        val ta = (a[1] and ANN_TRAFFIC) != 0
        val sub = if ((a[1] and ANN_TRAFFIC) != 0) a[2] else -1
        if (tp != dabTp || ta != dabTa || sub != dabTaSubCh) {
            Log.i(TAG, "dab %s: tp=%b ta=%b asu=%04x asw=%04x subch %d own %d".format(st.name, tp, ta,
                a[0], a[1], a[2], a[3]))
            dabTp = tp; dabTa = ta; dabTaSubCh = sub
            notifyListeners()
        }
        val v = io.github.carrisma1978.carpiradio.dab.DabImages.version
        io.github.carrisma1978.carpiradio.dab.DabImages.poll(st.sid)
        if (v != io.github.carrisma1978.carpiradio.dab.DabImages.version) notifyListeners()
    }

    /** Back to FM (any FM tuning, scan or seek calls this): stops the DAB decoder,
     *  restores the FM sample rate and auto gain, retunes the FM station. */
    fun leaveDab() {
        if (!dabPlaying && dabStation == null) return
        resetLiveMark()
        Log.i(TAG, "leave DAB ${dabStation?.name}")
        dabPlaying = false
        dabStation = null
        dabAudio?.let { it.join(1000); dabAudio = null }
        DabNative.stopPlay()
        dabTp = false; dabTa = false; dabTaSubCh = -1
        io.github.carrisma1978.carpiradio.dab.DabImages.clear()
        setSampleRate(FmReceiver.IN_RATE)
        setGain(null)
        tune(frequencyHz)
    }

    fun tune(freqHz: Int) {
        resetLiveMark()
        if (dabPlaying || dabStation != null) leaveDab()
        Log.i(TAG, "tune ${freqHz / 1e6} MHz")
        frequencyHz = freqHz
        receiver.resetStation()
        val hold = System.nanoTime() + Scanner.retuneHoldMs() * 1_000_000L
        receiver.rdsHoldUntilNs = hold
        if (!scanning) audioHoldUntilNs = hold
        sendCommand(0x01, freqHz - FmReceiver.OFFSET_HZ)
        notifyListeners()
    }

    fun mode(): String = if (dabStation != null) "dab" else playMode()

    /** play / paused / muted / standby / ta / scan (FM or DAB). */
    private fun playMode(): String = when {
        scanning -> "scan"
        taActive -> "ta"
        standby -> "standby"
        muted -> "muted"
        paused -> "paused"
        else -> "play"
    }

    /** rtl_tcp command codes (1 frequency, 2 rate, 3 gain mode, 4 gain, 8 AGC), sent to
     *  the built-in driver (which serialises them itself). */
    private fun sendCommand(cmd: Int, value: Int) {
        if (usbConn == null) return
        val r = UsbSdrNative.command(cmd, value)
        if (r < 0) Log.w(TAG, "driver: command $cmd value $value failed ($r)")
    }

    /**
     * Build 50: opens the dongle and checks that samples flow. A dongle left streaming when
     * an app was killed (e.g. an install while the radio played) opens and answers commands
     * but sends no samples, until it is reset. Recovery: (1) USB port reset from the app,
     * (2) re-authorise the USB device as root (Magisk; what tools/reset_dongle.sh does).
     */
    private fun openWithRecovery(conn0: UsbDeviceConnection, dev0: android.hardware.usb.UsbDevice):
            Triple<UsbDeviceConnection, android.hardware.usb.UsbDevice, Int> {
        var conn = conn0
        var dev = dev0
        fun openNative(): Int {
            val t = UsbSdrNative.open(conn.fileDescriptor, dev.deviceName)
            if (t < 0) Log.w(TAG, "driver: open failed ($t)")
            return t
        }
        var tuner = openNative()
        if (tuner >= 0 && UsbSdrNative.waitSamples(2000)) return Triple(conn, dev, tuner)

        // (1) USB port reset
        Log.w(TAG, "driver: dongle opened but sends no samples (stuck): resetting the USB port")
        UsbSdrNative.close()
        val r = UsbSdrNative.resetPort(conn.fileDescriptor)
        Thread.sleep(500)
        tuner = if (r == 0) openNative() else -1
        if (tuner >= 0 && UsbSdrNative.waitSamples(2000)) {
            Log.i(TAG, "driver: samples flowing after the USB port reset")
            return Triple(conn, dev, tuner)
        }
        UsbSdrNative.close()
        try { conn.close() } catch (_: Exception) {}

        // (2) re-authorise the device as root
        Log.w(TAG, "driver: still no samples: re-authorising the dongle as root")
        if (!running) throw IllegalStateException("stopped")
        if (!rootResetDongle(dev.vendorId, dev.productId))
            throw IllegalStateException("The SDR dongle is stuck (no samples). Unplug it, plug it back in and tap Play.")
        val ctx = appContext ?: throw IllegalStateException("no context")
        var again: Pair<UsbDeviceConnection, android.hardware.usb.UsbDevice>? = null
        for (i in 1..32) {                                  // up to 8 s for the dongle to come back
            if (!running) throw IllegalStateException("stopped")
            Thread.sleep(250)
            again = UsbSdr.open(ctx)
            if (again != null) break
        }
        if (again == null) {
            val back = UsbSdr.find(ctx) != null
            throw IllegalStateException(if (back) "The SDR dongle was reset: tap Play to allow it again."
                else "The SDR dongle did not come back after the reset. Unplug it and plug it back in.")
        }
        conn = again.first; dev = again.second
        tuner = openNative()
        if (tuner >= 0 && UsbSdrNative.waitSamples(3000)) {
            Log.i(TAG, "driver: samples flowing after the root reset")
            return Triple(conn, dev, tuner)
        }
        UsbSdrNative.close()
        try { conn.close() } catch (_: Exception) {}
        throw IllegalStateException("The SDR dongle sends no samples even after a reset. Unplug it and plug it back in.")
    }

    /** De-authorises and re-authorises the dongle's USB device as root (Magisk asks once). */
    private fun rootResetDongle(vid: Int, pid: Int): Boolean {
        val v = "%04x".format(vid); val p = "%04x".format(pid)
        val script = "for d in /sys/bus/usb/devices/*; do " +
            "if [ \"\$(cat \$d/idVendor 2>/dev/null)\" = \"$v\" ] && [ \"\$(cat \$d/idProduct 2>/dev/null)\" = \"$p\" ]; then " +
            "echo 0 > \$d/authorized; sleep 2; echo 1 > \$d/authorized; echo Done; fi; done"
        return try {
            val proc = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
            val finished = proc.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
            val out = if (finished) proc.inputStream.bufferedReader().readText().trim() else ""
            if (!finished) proc.destroy()
            val ok = finished && proc.exitValue() == 0 && out.contains("Done")
            Log.i(TAG, "driver: root reset ${if (ok) "done" else "failed"} (${if (finished) "exit ${proc.exitValue()}" else "timed out"}) $out")
            ok
        } catch (e: Exception) {
            Log.w(TAG, "driver: root reset not possible: ${e.message}")
            false
        }
    }

    /** Log: "usb-drop 0" (bytes the app could not take in time). */
    private fun driverLog() = "usb-drop ${UsbSdrNative.dropped()}"

    /** Every 30 s (Detailed log off): one line with what matters.
     *  FM:  "FM 104.00 'BBC Surrey' play: stereo, mark 8 (snr 24 dB), rds 1350/3 | level ... | cpu 54% usb-drop 0"
     *  DAB: "DAB 12C Heart London play: MP2 48000 Hz, mark 6 (snr 7.1), frame/aac/rs errors | fib .. audio .. fill-in .. | ..." */
    private fun logSummary(ds: DabStation?, underruns: Int) {
        if (ds != null) {
            val p = DabNative.playStatus().split('|')
            Log.i(TAG, "DAB %s %s %s: %s, mark %d (%s), errors: %s | %s | track under %d | %s | cpu %.0f%% %s".format(
                ds.channel, ds.name, playMode(), io.github.carrisma1978.carpiradio.dab.shortMode(p.getOrElse(0) { "" }).replace("…", ""),
                liveMark, p.getOrElse(2) { "" }, p.getOrElse(1) { "" }, DabNative.audioStats(), underruns,
                leveller.logText(), cpuLoad * 100, driverLog()))
        } else {
            val r = receiver.rds
            Log.i(TAG, "FM %.2f '%s' %s: %s, mark %d (snr %.0f dB), rds %d/%d%s | %s | cpu %.0f%% %s".format(
                frequencyHz / 1e6, r.ps, playMode(), if (receiver.stereo) "stereo" else "mono", liveMark, liveSnr,
                r.goodBlocks, r.badBlocks, if (r.tp) ", TP" else "", leveller.logText(), cpuLoad * 100, driverLog()))
        }
    }

    private fun runLoop() {
        var track: AudioTrack? = null
        try {
            if (!UsbSdrNative.loaded) throw IllegalStateException("The built-in SDR driver could not be loaded.")
            val ctx = appContext ?: throw IllegalStateException("no context")
            val usb = UsbSdr.open(ctx) ?: throw IllegalStateException(
                if (UsbSdr.find(ctx) == null) "No SDR dongle found. Plug it in and tap a preset."
                else "No permission for the SDR dongle. Tap a preset to ask again.")
            val (conn, dev, tunerType) = openWithRecovery(usb.first, usb.second)
            usbConn = conn
            tunerName = when (tunerType) { 5 -> "R820T"; 6 -> "R828D"; 1 -> "E4000"; else -> "type $tunerType" }
            Log.i(TAG, "driver: opened ${dev.productName ?: "dongle"} (%04x:%04x %s) tuner=$tunerName"
                .format(dev.vendorId, dev.productId, dev.deviceName))
            val readBlock: (ByteArray) -> Unit = { b ->
                val r = UsbSdrNative.read(b, b.size)
                if (r < 0) throw IOException(if (r == -1) "SDR dongle stopped (unplugged?)" else "no samples from the SDR dongle for 3 s")
            }

            sendCommand(0x02, FmReceiver.IN_RATE)                     // sample rate
            sendCommand(0x01, frequencyHz - FmReceiver.OFFSET_HZ)     // frequency
            sendCommand(0x03, 0)                                       // tuner gain: auto
            sendCommand(0x08, 0)                                       // RTL digital AGC off

            val minBuf = AudioTrack.getMinBufferSize(FmReceiver.AUDIO_RATE,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(FmReceiver.AUDIO_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build())
                .setBufferSizeInBytes(maxOf(minBuf * 4, FmReceiver.AUDIO_RATE * 4 / 4)) // >= 250 ms
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            audioTrack = track

            receiver.resetStation()
            audioHoldUntilNs = System.nanoTime() + START_SILENCE_MS * 1_000_000L
            state = if (paused) State.PAUSED else State.PLAYING
            notifyListeners()

            // 20 ms of IQ per block
            val chunk = FmReceiver.IN_RATE / 50 * 2
            val raw = ByteArray(chunk)
            val pcm = ShortArray(receiver.outputSizeFor(chunk))
            var lastLog = System.currentTimeMillis()
            var lastDetail = lastLog
            var busyNs = 0L
            var blocks = 0
            trackPaused = false

            while (running) {
                readBlock(raw)
                val t0 = System.nanoTime()
                val sink = spectrumSink
                val dab = dabPlaying || dabAudio != null || dabStation != null
                val n = when {
                    dab -> { DabNative.push(raw, chunk); 0 }   // audio: dabAudioLoop
                    sink != null -> { sink(raw, chunk); 0 }
                    else -> receiver.process(raw, chunk, pcm)
                }
                busyNs += System.nanoTime() - t0
                blocks++
                blockCount++
                if (dabPlaying && blockCount % 25 == 0L) dabStation?.let { pollDab(it) }
                if (blockCount % 50 == 0L) updateLiveMark(sink != null)

                if (dab) {
                    // track owned by dabAudioLoop
                } else if (paused || muted || n == 0 || System.nanoTime() < audioHoldUntilNs) {
                    if (!trackPaused) { track.pause(); track.flush(); trackPaused = true }
                } else if (n > 0) {
                    if (trackPaused) { track.play(); trackPaused = false }
                    leveller.process(pcm, n)
                    track.write(pcm, 0, n)
                }

                val now = System.currentTimeMillis()
                if (now - lastLog >= 5000) {
                    cpuLoad = busyNs / 1e9f / (blocks * 0.02f)
                    busyNs = 0; blocks = 0; lastLog = now
                    notifyListeners()
                }
                if (detailedLog && now - lastDetail >= 5000 || !detailedLog && now - lastDetail >= 30000) {
                    lastDetail = now
                    val ds = dabStation
                    if (!detailedLog) logSummary(ds, track.underrunCount)
                    else if (ds != null) Log.i(TAG, "dab %s %s %s: %s mode=%s cpu=%.0f%% | %s | track under %d | mark %d | %s | %s".format(
                        ds.channel, Integer.toHexString(ds.sid), ds.name, DabNative.playStatus(), mode(),
                        cpuLoad * 100, DabNative.audioStats(), track.underrunCount, liveMark, leveller.logText(), driverLog()))
                    else Log.i(TAG, String.format(
                        "f=%.2f MHz sig=%.1f dB pilot=%.3f stereo=%b rds sync=%b good=%d bad=%d pi=%04X ps='%s' tp=%b ta=%b audio=%.1f dB snr=%.1f dB mark %d mode=%s cpu=%.0f%% | %s | %s",
                        frequencyHz / 1e6, receiver.signalDb, receiver.pilotLevel, receiver.stereo,
                        receiver.rds.synced, receiver.rds.goodBlocks, receiver.rds.badBlocks,
                        receiver.rds.pi and 0xFFFF, receiver.rds.ps, receiver.rds.tp, receiver.rds.ta,
                        receiver.audioRatioDb(audioMark), receiver.snrDb(audioMark), liveMark, mode(), cpuLoad * 100, leveller.logText(), driverLog()))
                    audioMark = receiver.audioSnapshot()
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.e(TAG, "radio stopped: ${e.message}", e)
                error = e.message ?: e.javaClass.simpleName
                state = State.ERROR
            }
        } finally {
            usbConn?.let { c ->
                UsbSdrNative.close()
                try { c.close() } catch (_: Exception) {}
                usbConn = null
                Log.i(TAG, "driver: dongle released")
            }
            dabAudio?.let { it.join(1000); dabAudio = null }
            audioTrack = null
            try { track?.stop(); track?.release() } catch (_: Exception) {}
            running = false
            if (state != State.ERROR) state = State.STOPPED
            notifyListeners()
        }
    }
}
