package io.github.carrisma1978.carpiradio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.hardware.usb.UsbManager
import io.github.carrisma1978.carpiradio.sdr.UsbSdr
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Log
import io.github.carrisma1978.carpiradio.dab.DabNative
import io.github.carrisma1978.carpiradio.dab.DabStation
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Main screen (car layout chosen 11 Dec): station info, FM / DAB switch, TA button,
 * 12 presets, Tune window (scan, seek, fine tune), station list, options, exit.
 */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_AUTOSTART = "autostart"
        /** True while CarPi Radio's screen exists (open or in the background), for UsbAttachActivity. */
        @Volatile var alive = false; private set
        private const val REQ_NOTIF = 1
        private const val REQ_IMPORT = 2
        private val BTN = Color.rgb(40, 44, 52)
        private val AMBER = Color.rgb(255, 196, 0)
        private val NAVY = Color.rgb(11, 16, 32)        // the night logo's background (About)
        private val GRID_LINE = Color.rgb(64, 64, 64)     // 25% grey dividers between the bottom buttons
        private val DIM = Color.rgb(130, 140, 150)
        private val BG_DARK = Color.rgb(16, 18, 22)
        private const val MAX_NAME = 24   // longest preset name (DAB labels are 16)
    }

    private lateinit var presets: Presets
    private lateinit var root: LinearLayout
    private lateinit var freqView: TextView
    private lateinit var psView: TextView
    private lateinit var rtView: ScrollingTextView
    /** DAB slideshow / station logo, left of the station text (hidden on FM). */
    private lateinit var imageView: ImageView
    private var shownImage: android.graphics.Bitmap? = null
    private lateinit var statusView: TextView
    private lateinit var meter: SignalMeterView
    /** Text scale: height of the top area / 262 dp (build 53's area with the taskbar showing). */
    private var textScale = 1f
    private var lastMarkSave = 0L
    private lateinit var textBox: LinearLayout
    private lateinit var sideColumn: LinearLayout
    private lateinit var optionsButton: View
    private lateinit var fmButton: TextView
    private lateinit var dabButton: TextView
    private lateinit var taButton: TextView
    private val presetButtons = ArrayList<Button>()
    /** DAB station being tuned (shown instead of FM while it starts). */
    private var dabTuning: DabStation? = null
    /** Play presets.lastDab once the radio is connected (start-up in DAB mode). */
    private var resumeDab = false
    private var busyText = ""
    private val main = Handler(Looper.getMainLooper())
    private val listener: () -> Unit = { main.post { refresh() } }
    private val flash = Runnable { refresh() }
    private val ticker = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        alive = true
        presets = Presets(this)
        io.github.carrisma1978.carpiradio.dab.DabImages.init(java.io.File(filesDir, "logos"))
        io.github.carrisma1978.carpiradio.dab.DabNative.logStatus()
        setContentView(buildUi())
        applyBackground()
        applyFullScreen()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        if (!RadioEngine.isRunning) startRadio()
        ensureOverlay(false)
    }

    override fun onDestroy() {
        alive = false
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Autostart, or the dongle was plugged in (USB_DEVICE_ATTACHED, build 48).
        val attached = intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED
        if (attached) Log.i(RadioEngine.TAG, "SDR dongle plugged in")
        if ((intent.getBooleanExtra(EXTRA_AUTOSTART, false) || attached) && !RadioEngine.isRunning) {
            startRadio()
        }
    }

    override fun onResume() {
        super.onResume()
        synchronized(RadioEngine.listeners) { RadioEngine.listeners.add(listener) }
        main.post(ticker)
        // Back in CarPi Radio while it waits muted in TA standby: play again (takes the audio back).
        if (RadioEngine.isRunning && RadioEngine.standby) {
            Log.i(RadioEngine.TAG, "back in CarPi Radio during TA standby: playing again")
            RadioService.start(this, RadioEngine.frequencyHz)
        }
        // Another app (e.g. Poweramp) stopped the radio: coming back to CarPi Radio starts it again.
        if (RadioService.stoppedByOtherApp && !RadioEngine.isRunning) {
            RadioService.stoppedByOtherApp = false
            Log.i(RadioEngine.TAG, "back after another app stopped the radio: restarting")
            startRadio()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullScreen()      // bars can come back after dialogs / other apps
    }

    override fun onPause() {
        synchronized(RadioEngine.listeners) { RadioEngine.listeners.remove(listener) }
        main.removeCallbacks(ticker)
        main.removeCallbacks(flash)
        super.onPause()
    }

    /** Home (or Recents) pressed: the radio keeps playing - say so. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (RadioEngine.isRunning && RadioEngine.state == RadioEngine.State.PLAYING && !RadioEngine.muted) {
            Toast.makeText(this, "Radio still playing", Toast.LENGTH_SHORT).show()
        }
    }

    /** Back = radio off, dongle released, app closed. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = exitRadio()

    /**
     * Exit / Back (build 59): radio off, dongle released, then the app leaves memory
     * completely (closed, removed from recent apps, process ended), so nothing stays
     * resident. Home still leaves the radio playing.
     */
    private fun exitRadio() {
        if (exiting) return
        exiting = true
        Scanner.cancel()
        val dab = RadioEngine.dabStation
        val f = RadioEngine.frequencyHz
        val wasRunning = RadioEngine.isRunning
        RadioService.stop(this)
        finishAndRemoveTask()
        Thread({
            val t0 = System.currentTimeMillis()
            // wait for the service to stop the radio and release the dongle (max 5 s)
            // (stop() sets STOPPED only after the read thread has ended and the dongle is closed)
            while ((RadioEngine.isRunning || (RadioEngine.state != RadioEngine.State.STOPPED &&
                    RadioEngine.state != RadioEngine.State.ERROR)) &&
                System.currentTimeMillis() - t0 < 5000) Thread.sleep(50)
            if (wasRunning) presets.saveNow(f, dab) else presets.flush()
            Thread.sleep(300)                     // let the service finish onDestroy
            Log.i(RadioEngine.TAG, "exit: radio off after ${System.currentTimeMillis() - t0} ms, app closing")
            android.os.Process.killProcess(android.os.Process.myPid())
        }, "CarPiRadio-exit").start()
    }
    private var exiting = false

    // ---------------------------------------------------------------- radio control

    private fun startRadio() {
        val f = presets.lastFrequency
        if (RadioEngine.isRunning) { RadioService.start(this, f); return }
        RadioService.stoppedByOtherApp = false
        resumeDab = presets.lastDab != null        // start-up in DAB if DAB was playing last
        RadioEngine.appContext = applicationContext
        val d = UsbSdr.find(this)
        if (d != null && UsbSdr.hasPermission(this, d)) {
            RadioService.start(this, f)
        } else if (d != null) {
            statusView.text = "Asking for permission to use the SDR dongle…"
            UsbSdr.requestPermission(this, d) { ok ->
                if (ok) RadioService.start(this, presets.lastFrequency)
                else {
                    Log.w(RadioEngine.TAG, "driver: USB permission refused")
                    statusView.text = "No permission for the SDR dongle. Tap a preset to ask again."
                }
            }
        } else {
            Log.w(RadioEngine.TAG, "driver: no SDR dongle found on USB")
            statusView.text = "No SDR dongle found. Plug it in and tap a preset."
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_IMPORT -> if (resultCode == RESULT_OK) data?.data?.let { importCfg(it) }
        }
    }

    private fun tuneTo(hz: Int) {
        if (RadioEngine.detailedLog) Log.i(RadioEngine.TAG, "tuneTo ${hz / 1e6} MHz busy=${Scanner.busy} running=${RadioEngine.isRunning} state=${RadioEngine.state}")
        if (Scanner.busy) {
            Toast.makeText(this, "Busy: still tuning", Toast.LENGTH_SHORT).show()
            return
        }
        val f = clampFm(hz)
        presets.lastFrequency = f
        presets.lastDab = null; resumeDab = false
        if (RadioEngine.isRunning) RadioEngine.tune(f) else startRadio()
        refresh()
    }

    private fun needRadio(): Boolean {
        if (Scanner.busy) return false
        if (!RadioEngine.isRunning || RadioEngine.state != RadioEngine.State.PLAYING && RadioEngine.state != RadioEngine.State.PAUSED) {
            Toast.makeText(this, "Start the radio first", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun seek(dir: Int) {
        if (!needRadio()) return
        busyText = if (dir > 0) "Seeking up…" else "Seeking down…"
        presets.lastDab = null; resumeDab = false
        refresh()
        val floor = presets.scanFloor.takeIf { !it.isNaN() }
        Scanner.seek(dir, floor) { f ->
            main.post {
                busyText = ""
                if (f != null) presets.lastFrequency = f
                else Toast.makeText(this, "No station found", Toast.LENGTH_SHORT).show()
                refresh()
            }
        }
    }

    // ---------------------------------------------------------------- scan + station list

    // ---------------------------------------------------------------- DAB (stage 3)

    /** DAB list: tap a station to play it; Scan DAB; FM goes back to the FM station. */
    private fun showDab() {
        if (!DabNative.loaded) { Toast.makeText(this, "DAB library not loaded", Toast.LENGTH_LONG).show(); return }
        val list = presets.dabStations
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)) }
        var dlg: AlertDialog? = null
        if (list.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "No DAB stations yet. Tap Tune, then Scan DAB (takes about 3 minutes)."
                setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            })
        }
        val playing = RadioEngine.dabStation
        for (st in list) {
            box.addView(Button(this).apply {
                isAllCaps = false
                val m = presets.dabMark(st.freqHz)
                text = android.text.SpannableStringBuilder("${st.name}   ·   ${st.ensemble} (${st.channel})")
                    .apply { if (m >= 0) append("   ·   ").append(SignalMarks.bar(m)) }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                if (playing != null && playing.sid == st.sid && playing.channel == st.channel) setTextColor(AMBER)
                setOnClickListener { dlg?.dismiss(); playDab(st) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        }
        val scroll = ScrollView(this).apply { addView(box) }
        dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("DAB stations (${list.size})")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .create()
        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.9).toInt(),
            (resources.displayMetrics.heightPixels * 0.9).toInt())
    }

    private fun playDab(st: DabStation) {
        if (!RadioEngine.isRunning) {       // radio off: start it, then this DAB station
            presets.lastDab = st
            startRadio()
            refresh()
            return
        }
        // Build 66: a new choice interrupts a DAB station that is still starting (weak signal).
        if (Scanner.dabStarting) {
            busyText = "Tuning DAB: ${st.name}…"
            dabTuning = st
            refresh()
            if (Scanner.interruptDabPlay { main.post { if (dabTuning == st) playDab(st) } }) return
        }
        if (!needRadio()) return
        if (Scanner.busy) { Toast.makeText(this, "Busy: still tuning", Toast.LENGTH_SHORT).show(); return }
        busyText = "Tuning DAB: ${st.name}…"
        dabTuning = st
        refresh()
        Scanner.dabPlay(st) { err ->
            if (err == null) presets.lastDab = st
            main.post {
                if (dabTuning != st) return@post       // another station was chosen meanwhile
                busyText = ""
                dabTuning = null
                if (err != null) Scanner.dabFailText(st, err)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                refresh()
            }
        }
    }

    /** Scan Band III, save the audio services, then show the DAB list. */
    private fun startDabScan() {
        if (!needRadio()) return
        val text = TextView(this).apply {
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(16), dp(8), dp(16), dp(8)); this.text = "Starting…"
        }
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("DAB scan")
            .setView(text)
            .setNegativeButton("Cancel") { _, _ -> Scanner.cancel() }
            .setCancelable(false)
            .create()
        dlg.show()
        Scanner.dabScan(
            onProgress = { line -> main.post { text.text = line } },
            onDone = { list ->
                main.post {
                    dlg.dismiss()
                    if (list == null) Toast.makeText(this, "DAB scan cancelled", Toast.LENGTH_SHORT).show()
                    else {
                        // A weak scan must not lose stations found before: merge by channel + SId,
                        // the new scan's name wins.
                        val merged = LinkedHashMap<String, DabStation>()
                        for (s in presets.dabStations + list) merged["${s.channel}|${s.sid}"] = s
                        val all = merged.values.sortedBy { it.name.lowercase() }
                        presets.dabStations = all
                        presets.setDabMarks(Scanner.lastDabMarks.filterValues { it >= 0 })
                        Log.i(RadioEngine.TAG, "dab list: ${list.size} found, ${all.size} in list")
                        Toast.makeText(this, "DAB scan: ${list.size} found, ${all.size} in list", Toast.LENGTH_LONG).show()
                        showDab()
                    }
                    refresh()
                }
            })
    }

    private fun startScan() {
        if (!needRadio()) return
        presets.lastDab = null; resumeDab = false
        val graph = ScanGraphView(this)
        val phase = TextView(this).apply { setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(phase)
            addView(graph, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)))
        }
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Full band scan")
            .setView(box)
            .setNegativeButton("Cancel") { _, _ -> Scanner.cancel() }
            .setCancelable(false)
            .create()
        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.95).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)

        Scanner.fullScan(
            onUpdate = { main.post { graph.picture = Scanner.picture; phase.text = Scanner.picture.phase } },
            onDone = { list, floor ->
                main.post {
                    dlg.dismiss()
                    if (list == null) {
                        Toast.makeText(this, "Scan cancelled", Toast.LENGTH_SHORT).show()
                    } else {
                        presets.stations = list
                        presets.setFmMarks(list.filter { it.mark >= 0 }.associate { it.freqHz to it.mark })
                        presets.scanFloor = floor
                        scanFinished(list)
                    }
                    refresh()
                }
            })
    }

    private fun scanFinished(list: List<Scanner.Station>) {
        if (list.isEmpty()) {
            Toast.makeText(this, "No stations found - check the aerial", Toast.LENGTH_LONG).show()
            return
        }
        val best = list.sortedByDescending { it.level }.take(Presets.COUNT).sortedBy { it.freqHz }
        val fill = {
            for (i in 0 until Presets.COUNT) {
                val s = best.getOrNull(i)
                presets.set(i, s?.freqHz ?: 0)
                presets.setName(i, s?.ps ?: "")
            }
            Toast.makeText(this, "Presets filled with ${best.size} stations", Toast.LENGTH_SHORT).show()
            refresh()
        }
        if (!presets.anySet()) {
            fill()
            showStationList()
        } else {
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Found ${list.size} stations")
                .setMessage("Replace your presets with the ${best.size} strongest stations found?\n\n" +
                    "Keep = keep your presets (the station list is still saved).")
                .setPositiveButton("Replace") { _, _ -> fill(); showStationList() }
                .setNegativeButton("Keep") { _, _ -> showStationList() }
                .show()
        }
    }

    private fun showStationList() {
        val list = presets.stations
        if (list.isEmpty()) {
            Toast.makeText(this, "No station list yet - tap Scan", Toast.LENGTH_SHORT).show()
            return
        }
        // graph: the last scan picture, or rebuilt from the saved list after a restart
        val pic = if (Scanner.picture.kind.any { it >= 2 }) Scanner.picture else Scanner.Picture().also { p ->
            for (s in list) {
                val ch = Scanner.channelOf(s.freqHz)
                p.level[ch] = s.level; p.kind[ch] = if (s.stereo) 3 else 2; p.name[ch] = s.ps.ifEmpty { null }
            }
        }
        var dlg: AlertDialog? = null
        val graph = ScanGraphView(this).apply {
            picture = pic; tunedHz = currentFreq()
            onTap = { f -> tuneTo(f); tunedHz = f }
        }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (s in list.sortedBy { it.freqHz }) {
            val b = Button(this).apply {
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.MONOSPACE
                setTextColor(if (s.freqHz == currentFreq()) AMBER else Color.WHITE)
                background = rounded(BTN)
                text = android.text.SpannableStringBuilder(String.format("%6s  %-8s  %s%s  ", formatMhz(s.freqHz),
                    s.ps.ifEmpty { "—" }, if (s.stereo) "stereo" else "mono  ", if (s.tp) "  TP" else "    "))
                    .append(SignalMarks.bar(presets.fmMark(s.freqHz)))
                setOnClickListener { tuneTo(s.freqHz); dlg?.dismiss() }
            }
            rows.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { setMargins(0, dp(3), 0, dp(3)) })
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
            // Size the list to the screen (1024x600 here): title, Close button, status bar and
            // taskbar take ~240 dp, so a fixed 230 dp list pushed the dialog off the bottom.
            val graphH = dp(150)
            val listH = (resources.displayMetrics.heightPixels - graphH - dp(250)).coerceIn(dp(100), dp(400))
            addView(graph, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, graphH))
            addView(ScrollView(this@MainActivity).apply { addView(rows) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listH))
        }
        dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Stations (${list.size})  ·  tap to tune")
            .setView(box)
            .setNegativeButton("Close", null)
            .create()
        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.95).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // ---------------------------------------------------------------- options

    private fun showOptions() {
        val pad = dp(16)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        fun label(t: String) = TextView(this).apply { text = t; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }

        // Solid background colour (the transparency option is gone: see applyBackground)
        box.addView(label("Background colour"))
        val swatches = mutableListOf<TextView>()
        fun markSwatches() = swatches.forEach { sw ->
            sw.text = if ((sw.tag as Int) == presets.background) "✓" else ""
        }
        for (row in Presets.BACKGROUNDS.chunked(5)) {
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                for ((name, rgb) in row) {
                    val sw = TextView(this@MainActivity).apply {
                        tag = rgb
                        gravity = Gravity.CENTER
                        setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                        background = GradientDrawable().apply {
                            setColor(Color.rgb(rgb shr 16 and 0xFF, rgb shr 8 and 0xFF, rgb and 0xFF))
                            setStroke(dp(2), Color.GRAY); cornerRadius = dp(6).toFloat()
                        }
                        contentDescription = name
                        setOnClickListener { presets.background = rgb; markSwatches(); applyBackground() }
                    }
                    swatches += sw
                    addView(sw, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
                }
            })
        }
        markSwatches()

        box.addView(Switch(this).apply {
            text = "Force mono (weak stations)"
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isChecked = presets.forceMono
            setOnCheckedChangeListener { _, on ->
                presets.forceMono = on
                RadioEngine.receiver.stereoAllowed = !on
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))

        box.addView(Switch(this).apply {
            text = "Full screen (swipe up from the bottom for the taskbar)"
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isChecked = presets.fullScreen
            setOnCheckedChangeListener { _, on -> presets.fullScreen = on; applyFullScreen() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))

        box.addView(Switch(this).apply {
            text = "Volume levelling (all stations, FM and DAB, at the same loudness)"
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isChecked = presets.levelling
            setOnCheckedChangeListener { _, on ->
                presets.levelling = on
                RadioEngine.leveller.enabled = on
                Log.i(RadioEngine.TAG, "volume levelling ${if (on) "on" else "off"}")
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))

        box.addView(Switch(this).apply {
            text = "Detailed log (for fault-finding: more lines, more often)"
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isChecked = presets.detailedLog
            setOnCheckedChangeListener { _, on ->
                presets.detailedLog = on
                RadioEngine.detailedLog = on
                Log.i(RadioEngine.TAG, "detailed log ${if (on) "on" else "off"}")
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))

        fun small(text: String, onClick: () -> Unit) = button(text, 1f, onClick).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { setMargins(dp(5), dp(10), dp(5), dp(4)) }
        }
        box.addView(row(
            small("Export settings") { exportCfg() },   // writes Download/CarPi-Radio.cfg
            small("Import settings") { pickImport() },  // reads a CarPi-Radio.cfg (or an old radio.cfg)
        ))

        val title = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(18), dp(16), dp(4))
            addView(TextView(this@MainActivity).apply {
                text = "Options"; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@MainActivity).apply {
                text = "ⓘ"; gravity = Gravity.CENTER
                setTextColor(Color.rgb(200, 200, 200)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                contentDescription = "About"
                setOnClickListener { showAbout() }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setCustomTitle(title)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done", null)
            .show()
    }

    // ---------------------------------------------------------------- About

    private fun showAbout() {
        val pad = dp(20)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, dp(8)) }
        fun head(t: String) = box.addView(label(18f, AMBER).apply { text = t; typeface = Typeface.DEFAULT_BOLD },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
        fun body(t: String) = box.addView(label(16f, Color.rgb(220, 220, 220)).apply { text = t; setLineSpacing(0f, 1.15f) })

        // The night logo (see-through, 330 × 110 dp) with the name beside it, on the logo's navy.
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply { setImageResource(R.drawable.carpi_logo) },
                LinearLayout.LayoutParams(dp(330), dp(110)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), 0, 0, 0)
                addView(label(34f, Color.WHITE).apply { text = "CarPi Radio"; typeface = Typeface.DEFAULT_BOLD })
                addView(label(16f, Color.rgb(220, 220, 220)).apply { text = "Created by Adam Carr & Claude" })
                addView(label(16f, Color.rgb(220, 220, 220)).apply {
                    text = "Version ${BuildConfig.VERSION_NAME}  ·  built ${BuildConfig.BUILD_DATE}" })
            })
        })

        head("Designed for")
        body("Raspberry Pi 4 running LineageOS 24 (Android 17), 1024 × 600 touch screen\n" +
            "RTL-SDR USB dongle: Nooelec NESDR SMArt v5 (RTL2832U + R820T tuner)\n" +
            "FM 87.5–108 MHz with RDS (station name, radio text, traffic)\n" +
            "DAB and DAB+ in Band III (174–240 MHz)")

        head("This device")
        val d = UsbSdr.find(this)
        val dongle = when {
            d == null -> "Dongle: not found on USB"
            RadioEngine.isRunning && RadioEngine.tunerName.isNotEmpty() ->
                "Dongle: ${d.productName ?: "RTL-SDR"}, tuner ${RadioEngine.tunerName}, built-in driver"
            else -> "Dongle: ${d.productName ?: "RTL-SDR"} (radio not running)"
        }
        val fmSet = (0 until Presets.COUNT).count { presets.get(it) > 0 }
        val dabSet = (0 until Presets.COUNT).count { presets.dab(it) != null }
        body("$dongle\n" +
            "FM: ${presets.stations.size} stations in the list, $fmSet presets\n" +
            "DAB: ${presets.dabStations.size} stations in the list, $dabSet presets")

        head("Source code used (thank you)")
        body("welle.io DAB decoder (GPL-2.0-or-later)\n" +
            "faad2, DAB+ AAC decoder (GPL-2.0-or-later)\n" +
            "mpg123, DAB MP2 decoder (LGPL-2.1)\n" +
            "KISS FFT (BSD-3-Clause)\n" +
            "FEC library by Phil Karn (LGPL-2.1)\n" +
            "librtlsdr (GPL-2.0-or-later) and libusb (LGPL-2.1-or-later), " +
            "Android versions from rtl_tcp_andro by Martin Marinov")

        head("Licence")
        body("CarPi Radio is free software under the GNU GPL version 3.0. " +
            "It comes with ABSOLUTELY NO WARRANTY.\n" +
            "Source code: github.com/CARRisma1978/CarPi-Radio")

        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Close", null)
            .create()
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(NAVY))
        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.7).toInt(),
            (resources.displayMetrics.heightPixels * 0.9).toInt())
    }

    // ---------------------------------------------------------------- traffic pop-up permission

    private fun overlayAllowed() = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)

    /**
     * The traffic pop-up needs "Display over other apps", which Android never grants on
     * install. On a rooted device the app grants it to itself (Magisk asks once); otherwise
     * it explains and opens the setting, once at start-up (or when TA is switched on).
     */
    private fun ensureOverlay(always: Boolean) {
        if (overlayAllowed()) return
        Thread({
            val rooted = try {
                val p = ProcessBuilder("su", "-c", "appops set $packageName SYSTEM_ALERT_WINDOW allow")
                    .redirectErrorStream(true).start()
                val done = p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
                if (!done) p.destroy()
                done && p.exitValue() == 0
            } catch (e: Exception) { false }
            main.post {
                if (overlayAllowed()) {
                    Log.i(RadioEngine.TAG, "traffic pop-up: permission granted with root")
                    return@post
                }
                Log.i(RadioEngine.TAG, "traffic pop-up: no permission (root ${if (rooted) "ran" else "not available"})")
                if (!always && presets.overlayAsked) return@post
                presets.overlayAsked = true
                if (isFinishing) return@post
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Traffic pop-up")
                    .setMessage("To show traffic announcements over other apps (e.g. Maps), CarPi Radio needs " +
                        "\"Display over other apps\".\n\nTap Allow, then switch CarPi Radio on.")
                    .setPositiveButton("Allow") { _, _ ->
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")))
                        } catch (e: Exception) {
                            Toast.makeText(this, "Not available: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Not now", null)
                    .show()
            }
        }, "CarPiRadio-overlay").start()
    }

    /**
     * Solid background colour. The old transparency option (wallpaper showing through)
     * made the HDMI screen interfere with DAB (10 Dec: FIB errors 13-30% with the
     * wallpaper visible, 2-5% opaque, 0-1% with the screen off), so it was removed.
     */
    private fun applyBackground() {
        val c = presets.background
        root.setBackgroundColor(Color.rgb(c shr 16 and 0xFF, c shr 8 and 0xFF, c and 0xFF))
    }

    /**
     * Full screen option: hides the status bar and the taskbar / navigation bar. The taskbar
     * draws rounded corners over the bottom of every app (10 Dec), so this squares them off.
     * A swipe up from the bottom shows the bars for a few seconds.
     */
    @Suppress("DEPRECATION")
    private fun applyFullScreen() {
        val on = presets.fullScreen
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            if (on) {
                c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(android.view.WindowInsets.Type.systemBars())
            } else {
                c.show(android.view.WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = if (on)
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            else 0
        }
    }

    /** Writes Download/CarPi-Radio.cfg (overwrites the copy this app saved before). */
    private fun exportCfg() {
        if (Build.VERSION.SDK_INT < 29) { Toast.makeText(this, "Needs Android 10 or later", Toast.LENGTH_SHORT).show(); return }
        try {
            val text = presets.exportText()
            val resolver = contentResolver
            val coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            var uri: Uri? = null
            resolver.query(coll, arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                arrayOf("CarPi-Radio.cfg", Environment.DIRECTORY_DOWNLOADS + "/"), null)?.use { c ->
                if (c.moveToFirst()) uri = Uri.withAppendedPath(coll, c.getLong(0).toString())
            }
            if (uri == null) {
                uri = resolver.insert(coll, ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, "CarPi-Radio.cfg")
                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                })
            }
            val u = uri ?: throw IllegalStateException("could not create the file")
            resolver.openOutputStream(u, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            var name = "CarPi-Radio.cfg"
            resolver.query(u, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
            Toast.makeText(this, "Saved Download/$name", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Log.e(RadioEngine.TAG, "export failed", e)
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun pickImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_IMPORT)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No file picker available", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importCfg(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
            val n = presets.importText(text)
            RadioEngine.receiver.stereoAllowed = !presets.forceMono
            RadioEngine.leveller.enabled = presets.levelling
            RadioEngine.detailedLog = presets.detailedLog
            applyBackground()
            applyFullScreen()
            refresh()
            Toast.makeText(this, "Loaded $n settings", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(10).toFloat() }

    private fun button(text: String, weight: Float = 1f, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(Color.WHITE)
            background = rounded(BTN)
            layoutParams = LinearLayout.LayoutParams(0, dp(68), weight).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            setOnClickListener { onClick() }
        }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false        // else 2-line buttons drop below 1-line ones
        views.forEach { addView(it) }
    }

    private fun label(sizeSp: Float, color: Int) = TextView(this).apply {
        setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    /** One half of the FM / DAB switch, or the TA button (74 x 50 dp, top right). */
    private fun sideButton(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        setOnClickListener { onClick() }
    }

    private fun styleSide(v: TextView, on: Boolean, corners: FloatArray) {
        v.setTextColor(if (on) BG_DARK else Color.WHITE)
        v.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        v.background = GradientDrawable().apply {
            setColor(if (on) AMBER else BTN)
            cornerRadii = corners
        }
    }

    /**
     * Car layout (chosen 11 Dec, option A revised): station info in the top area
     * (DAB: logo left, text right; FM or no logo: text centred), FM / DAB switch and TA
     * button top right, 12 presets in two rows, then Tune / List / Options / Exit.
     * Build 67: meter on the left, power (Exit) button top right, radio text on its own
     * full-width line. Build 68: no bottom row; Options = gear top left, right column
     * power / FM / DAB / TA / Tune / List as separate buttons.
     */
    private fun buildUi(): View {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)      // build 66: the button grid reaches the sides and bottom
        }
        // Same text sizes on FM and DAB; one line each so it fits above the presets
        // even with the taskbar showing (build 51 test: 96 sp FM text ran under the presets).
        // Text sizes scale with the top area (bigger in full screen); a line that is too
        // wide shrinks to fit (fitText). Radio text / DLS scrolls sideways when long.
        freqView = label(48f, Color.WHITE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        psView = label(28f, AMBER).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        meter = SignalMeterView(this)
        rtView = ScrollingTextView(this).apply { color = Color.rgb(200, 200, 200) }
        statusView = label(16f, Color.rgb(130, 140, 150)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        // Build 67: name, ensemble / PS and status evenly spaced (equal spacers between and
        // around them); the radio text / DLS has its own full-width line underneath.
        fun spacer() = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, 0, 1f) }
        textBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(spacer())
            addView(freqView)
            addView(spacer())
            addView(psView)
            addView(spacer())
            addView(statusView)
            addView(spacer())
        }
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(imageView, LinearLayout.LayoutParams(dp(360), dp(270)).apply {
                setMargins(0, 0, dp(20), 0); gravity = Gravity.CENTER_VERTICAL
            })
            addView(textBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        fmButton = sideButton("FM") { chooseFm() }
        dabButton = sideButton("DAB") { chooseDab() }
        taButton = sideButton("TA") {
            presets.taEnabled = !presets.taEnabled
            Log.i(RadioEngine.TAG, "TA button: traffic announcements ${if (presets.taEnabled) "on" else "off"}")
            Toast.makeText(this, if (presets.taEnabled) "Traffic announcements on" else "Traffic announcements off", Toast.LENGTH_SHORT).show()
            if (presets.taEnabled) ensureOverlay(true)
            refresh()
        }
        // Build 68: right column of separate 74 x 50 dp buttons, 16 dp apart:
        // power (= Exit), FM, DAB, TA, Tune, List. Options is the gear top left.
        val buttons = LinearLayout(this).also { sideColumn = it }.apply {
            orientation = LinearLayout.VERTICAL
            listOf(
                iconButton(R.drawable.ic_power, "Exit") { exitRadio() },
                fmButton, dabButton, taButton,
                iconButton(R.drawable.ic_tune, "Tune") { showTune(RadioEngine.dabStation != null || dabTuning != null) },
                iconButton(R.drawable.ic_list, "List") { if (RadioEngine.dabStation != null || dabTuning != null) showDab() else showStationList() },
            ).forEachIndexed { i, v ->
                addView(v, LinearLayout.LayoutParams(dp(74), dp(50)).apply { if (i > 0) topMargin = dp(16) })
            }
        }
        // Signal meter down the left edge (number underneath), from below the Options
        // button to just above the radio text; radio text full width at the bottom.
        val upper = android.widget.FrameLayout(this).apply {
            optionsButton = iconButton(R.drawable.ic_options, "Options") { showOptions() }
            addView(optionsButton,
                android.widget.FrameLayout.LayoutParams(dp(74), dp(50), Gravity.TOP or Gravity.START).apply { topMargin = dp(4) })
            addView(meter, android.widget.FrameLayout.LayoutParams(dp(30), ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START).apply { setMargins(0, dp(70), 0, dp(4)) })
            addView(info, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                .apply { leftMargin = dp(44) })
            addView(buttons, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END).apply { setMargins(0, dp(4), dp(4), 0) })
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(upper, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(rtView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(8), dp(4), dp(8), dp(6)) })
        }
        root.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            .apply { setMargins(dp(8), 0, dp(8), 0) })
        // Scale the text and the logo to the top area (it grows in full screen).
        top.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            if (b - t != ob - ot && b > t) main.post { topAreaChanged(b - t) }
        }
        upper.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            if (b - t != ob - ot && b > t) main.post { logoAreaChanged(b - t) }
        }

        // Build 65: the presets form one grid: no gaps, square buttons,
        // 3 dp dividers in 25% grey (the grid's background showing between the buttons).
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(GRID_LINE)
        }
        fun gridRow(r: Int, height: Int) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            grid.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(height))
                .apply { if (r > 0) topMargin = dp(3) })
        }
        fun gridCell(row: LinearLayout, b: View) {
            b.background = ColorDrawable(BTN)
            b.stateListAnimator = null                   // no shadow over the divider lines
            b.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                .apply { if (row.childCount > 0) leftMargin = dp(3) }
            row.addView(b)
        }

        // 12 presets, two rows of 6 (FM presets in FM, DAB presets in DAB)
        for (r in 0 until 2) {
            val presetRow = gridRow(r, 66)
            for (c in 0 until Presets.PAGE) {
                val i = r * Presets.PAGE + c
                val b = button("") { presetTapped(i) }.apply {
                    maxLines = 2
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setPadding(dp(10), 0, dp(10), 0)     // build 58: text kept off the sides
                    setOnLongClickListener { presetSave(i); true }
                }
                presetButtons.add(b)
                gridCell(presetRow, b)
            }
        }

        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(4) })
        refresh()
        return root
    }

    /** Icon-only button, same shape as FM / DAB / TA (build 68). */
    private fun iconButton(icon: Int, name: String, onClick: () -> Unit) = ImageView(this).apply {
        setImageResource(icon)
        scaleType = ImageView.ScaleType.CENTER
        background = GradientDrawable().apply { setColor(BTN); cornerRadius = dp(10).toFloat() }
        contentDescription = name
        setOnClickListener { onClick() }
    }

    /** Logo size from the space above the radio text line. */
    private fun logoAreaChanged(h: Int) {
        // Build 70: the 6 side buttons shrink to fit when the status bar and taskbar
        // show (not full screen): 50 dp high with 16 dp gaps at most, 8 dp gaps at least.
        val room = h - dp(4)
        val bh = minOf(dp(50), (room - 5 * dp(8)) / 6)
        val gap = minOf(dp(16), (room - 6 * bh) / 5)
        for (i in 0 until sideColumn.childCount) {
            sideColumn.getChildAt(i).layoutParams = (sideColumn.getChildAt(i).layoutParams as LinearLayout.LayoutParams)
                .apply { height = bh; if (i > 0) topMargin = gap }
        }
        optionsButton.layoutParams = optionsButton.layoutParams.apply { height = bh }
        meter.layoutParams = (meter.layoutParams as android.widget.FrameLayout.LayoutParams)
            .apply { topMargin = dp(4) + bh + gap }
        Log.i(RadioEngine.TAG, "screen: side buttons %d dp, gaps %d dp".format(bh * 160 / resources.displayMetrics.densityDpi, gap * 160 / resources.displayMetrics.densityDpi))
        val lh = h - 2 * (dp(4) + bh + dp(8))   // centred, so it stays clear of the Options button
        val lw = minOf(lh * 4 / 3, dp(360))
        imageView.layoutParams = (imageView.layoutParams as LinearLayout.LayoutParams).apply {
            width = lw; height = lw * 3 / 4
        }
    }

    private fun topAreaChanged(h: Int) {
        textScale = (h / dp(262).toFloat()).coerceIn(0.8f, 2f)
        Log.i(RadioEngine.TAG, "screen: top area ${h * 160 / resources.displayMetrics.densityDpi} dp, text scale %.2f".format(textScale))
        refresh()
    }

    /** Size [baseSp] x textScale, smaller if the text is wider than the space beside it. */
    private fun fitText(v: TextView, baseSp: Float) {
        var px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, baseSp * textScale, resources.displayMetrics)
        val room = textBox.width - textBox.paddingLeft - textBox.paddingRight
        if (room > 0) {
            val p = android.text.TextPaint(v.paint).apply { textSize = px }
            val w = android.text.Layout.getDesiredWidth(v.text, p)
            if (w > room) px = maxOf(px * room / w * 0.98f, px * 0.4f)
        }
        if (Math.abs(v.textSize - px) > 0.5f) v.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
    }

    private fun setIfChanged(v: TextView, t: CharSequence) {
        if (v.text.toString() != t.toString()) v.text = t
    }

    private fun presetTapped(i: Int) {
        if (RadioEngine.dabStation != null || dabTuning != null) {
            val st = presets.dab(i)
            Log.i(RadioEngine.TAG, "dab preset ${i + 1} tapped: ${st?.name ?: "empty"}")
            if (st != null) { if (!Scanner.busy || Scanner.dabStarting) playDab(st) }
            else Toast.makeText(this, "Long-press to save the current DAB station here", Toast.LENGTH_SHORT).show()
            return
        }
        val f = presets.get(i)
        Log.i(RadioEngine.TAG, "preset ${i + 1} tapped: stored=${f / 1e6} MHz name='${presets.name(i)}'")
        if (f > 0) tuneTo(f) else Toast.makeText(this, "Long-press to save the current station here", Toast.LENGTH_SHORT).show()
    }

    /**
     * Long-press: save the station playing to preset [i]. A dialog shows the name to use,
     * filled in with the station's name (RDS PS on FM, service label on DAB, or the
     * preset's own name if it already holds this station), and it can be edited.
     * The station is taken when the button is pressed, so tuning meanwhile doesn't matter.
     */
    private fun presetSave(i: Int) {
        val dab = RadioEngine.dabStation
        val f = currentFreq()
        val suggested = if (dab != null) {
            val old = presets.dab(i)
            if (old != null && old.sid == dab.sid && old.channel == dab.channel) old.name else dab.name
        } else {
            val old = presets.name(i)
            if (presets.get(i) == f && old.isNotEmpty()) old else RadioEngine.receiver.rds.ps.trim()
        }
        val where = if (dab != null) "DAB preset ${i + 1}" else "preset ${i + 1}"
        val edit = android.widget.EditText(this).apply {
            setText(suggested.trim())
            setSelection(text.length)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(Color.WHITE)
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(MAX_NAME))
            hint = "Station name"
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@MainActivity).apply {
                text = if (dab != null) "${dab.name.trim()}  ·  DAB ${dab.channel}" else "FM ${formatMhz(f)} MHz"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(Color.rgb(170, 175, 180))
            })
            addView(edit)
        }
        var dlg: AlertDialog? = null
        fun save() {
            val name = edit.text.toString().replace(Regex("\\s+"), " ").trim()
            if (dab != null) {
                val st = dab.copy(name = name.ifEmpty { dab.name.trim() })
                presets.setDab(i, st)
                Log.i(RadioEngine.TAG, "dab preset ${i + 1} saved: '${st.name}' (broadcast '${dab.name.trim()}') ${dab.channel} ${Integer.toHexString(dab.sid)}")
            } else {
                presets.set(i, f)
                presets.setName(i, name)
                Log.i(RadioEngine.TAG, "preset ${i + 1} saved: ${formatMhz(f)} MHz '$name'")
            }
            Toast.makeText(this, "Saved to $where", Toast.LENGTH_SHORT).show()
            dlg?.dismiss()
            refresh()
        }
        edit.setOnEditorActionListener { _, _, _ -> save(); true }
        dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Save to $where")
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.setOnShowListener { dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() } }
        dlg.show()
        edit.requestFocus()
    }

    /**
     * Preset label that fits its button: FM = frequency line + name line, DAB = name on up
     * to 2 lines. The name shrinks from 18 sp down to 12 sp until it fits, then ends in "…".
     * Recomputed only when the text or the button width changes.
     */
    private fun setPresetLabel(b: Button, top: String?, name: String) {
        val w = b.width - b.paddingLeft - b.paddingRight
        val key = "$w|$top|$name"
        if (b.tag == key) return
        b.tag = key
        if (w <= 0 || name.isEmpty()) { b.text = top ?: name; return }
        val paint = android.text.TextPaint(b.paint)
        val lines = if (top == null) 2 else 1
        var px = sp(18f)
        var label: CharSequence = name
        while (true) {
            paint.textSize = px
            val layout = android.text.StaticLayout.Builder.obtain(name, 0, name.length, paint, w)
                .setMaxLines(lines + 1).build()
            // fits: no more lines than allowed and no word broken in the middle
            val words = name.split(" ").maxOf { paint.measureText(it) }
            if (layout.lineCount <= lines && words <= w) break
            if (px <= sp(12f)) {
                label = if (lines == 1) TextUtils.ellipsize(name, paint, w.toFloat(), TextUtils.TruncateAt.END)
                else {   // first line as it wraps, the rest on line 2 ending in "…"
                    val l = android.text.StaticLayout.Builder.obtain(name, 0, name.length, paint, w).build()
                    val cut = l.getLineEnd(0)
                    name.substring(0, cut).trimEnd() + "\n" +
                        TextUtils.ellipsize(name.substring(cut).trim(), paint, w.toFloat(), TextUtils.TruncateAt.END)
                }
                break
            }
            px -= sp(1f)
        }
        val sb = android.text.SpannableStringBuilder()
        if (top != null) sb.append(top).append('\n')
        val start = sb.length
        sb.append(label)
        sb.setSpan(android.text.style.AbsoluteSizeSpan(px.toInt()), start, sb.length, 0)
        b.text = sb
    }

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    // ---------------------------------------------------------------- FM / DAB switch

    private fun chooseFm() {
        if (Scanner.dabStarting && Scanner.interruptDabPlay { main.post { dabTuning = null; busyText = ""; chooseFm() } }) return
        if (Scanner.busy) { Toast.makeText(this, "Busy: still tuning", Toast.LENGTH_SHORT).show(); return }
        Log.i(RadioEngine.TAG, "FM button")
        presets.lastDab = null; resumeDab = false
        if (!RadioEngine.isRunning) { startRadio(); return }
        if (RadioEngine.dabStation != null) RadioEngine.leaveDab()
        refresh()
    }

    /** DAB: back to the last DAB station played, else the first DAB preset / list entry. */
    private fun chooseDab() {
        if (RadioEngine.dabStation != null) return
        if (Scanner.busy) { Toast.makeText(this, "Busy: still tuning", Toast.LENGTH_SHORT).show(); return }
        val st = presets.dabRecent ?: (0 until Presets.COUNT).firstNotNullOfOrNull { presets.dab(it) }
            ?: presets.dabStations.firstOrNull()
        Log.i(RadioEngine.TAG, "DAB button: ${st?.name ?: "no DAB stations yet"}")
        if (st == null) {
            Toast.makeText(this, "No DAB stations yet: tap Scan DAB", Toast.LENGTH_LONG).show()
            showTune(true)
            return
        }
        playDab(st)
    }

    // ---------------------------------------------------------------- Tune window

    /**
     * Tune window, half the screen wide. FM: Scan, Seek, -/+ 0.1. DAB: Scan DAB, previous /
     * next station in the DAB list, previous / next multiplex. Stays open while tuning;
     * Close or a tap outside closes it. A scan closes it (the station list follows).
     */
    private fun showTune(dab: Boolean) {
        val pad = dp(18)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val now = label(if (dab) 26f else 34f, AMBER).apply { gravity = Gravity.END; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(24f, Color.WHITE).apply { text = if (dab) "Tune · DAB" else "Tune · FM"; typeface = Typeface.DEFAULT_BOLD })
            addView(now, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        })
        var dlg: AlertDialog? = null
        fun big(text: String, onClick: () -> Unit) = button(text, 1f, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(60), 1f).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) }
        }
        fun pair(a: Button, b: Button) = row(a, b)
        box.addView(row(big(if (dab) "Scan DAB" else "Scan FM band") {
            dlg?.dismiss(); if (dab) startDabScan() else startScan()
        }), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        if (dab) {
            box.addView(pair(big("◀◀ Station") { stepDab(-1, false) }, big("Station ▶▶") { stepDab(+1, false) }))
            box.addView(pair(big("◀ Multiplex") { stepDab(-1, true) }, big("Multiplex ▶") { stepDab(+1, true) }))
        } else {
            box.addView(pair(big("◀◀ Seek") { seek(-1) }, big("Seek ▶▶") { seek(+1) }))
            box.addView(pair(big("− 0.1") { tuneTo(currentFreq() - Presets.STEP) }, big("+ 0.1") { tuneTo(currentFreq() + Presets.STEP) }))
        }
        box.addView(row(big("Close") { dlg?.dismiss() }.apply {
            background = rounded(Color.rgb(58, 64, 72))
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(5), dp(14), dp(5), dp(0)) }
        }))
        val update = object : Runnable {
            override fun run() {
                now.text = if (dab) (dabTuning ?: RadioEngine.dabStation)?.name ?: ""
                    else formatMhz(currentFreq()) + " MHz"
                main.postDelayed(this, 300)
            }
        }
        dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(box)
            .create()
        dlg.setCanceledOnTouchOutside(true)
        dlg.setOnDismissListener { main.removeCallbacks(update) }
        dlg.show()
        dlg.window?.setLayout(resources.displayMetrics.widthPixels / 2, ViewGroup.LayoutParams.WRAP_CONTENT)
        main.post(update)
    }

    /** Next / previous DAB station in the saved list, or the first station of the next multiplex. */
    private fun stepDab(dir: Int, multiplex: Boolean) {
        if (Scanner.busy && !Scanner.dabStarting) { Toast.makeText(this, "Busy: still tuning", Toast.LENGTH_SHORT).show(); return }
        val list = presets.dabStations
        if (list.isEmpty()) { Toast.makeText(this, "No DAB stations yet: tap Scan DAB", Toast.LENGTH_SHORT).show(); return }
        val cur = dabTuning ?: RadioEngine.dabStation
        val next = if (!multiplex) {
            val idx = list.indexOfFirst { cur != null && it.sid == cur.sid && it.channel == cur.channel }
            if (idx < 0) list.first() else list[((idx + dir) % list.size + list.size) % list.size]
        } else {
            val freqs = list.map { it.freqHz }.distinct().sorted()
            val idx = freqs.indexOf(cur?.freqHz ?: -1)
            val f = if (idx < 0) freqs.first() else freqs[((idx + dir) % freqs.size + freqs.size) % freqs.size]
            list.first { it.freqHz == f }
        }
        Log.i(RadioEngine.TAG, "tune ${if (multiplex) "multiplex" else "station"} ${if (dir > 0) "next" else "previous"}: ${next.name} (${next.channel})")
        playDab(next)
    }

    private fun currentFreq() = if (RadioEngine.isRunning) RadioEngine.frequencyHz else presets.lastFrequency

    private fun refresh() {
        if (!::freqView.isInitialized) return
        val rx = RadioEngine.receiver
        if (resumeDab && RadioEngine.state == RadioEngine.State.PLAYING && !Scanner.busy) {
            resumeDab = false
            presets.lastDab?.let { Log.i(RadioEngine.TAG, "resume DAB ${it.name}"); playDab(it) }
        }
        val dab = RadioEngine.dabStation ?: dabTuning ?: if (resumeDab) presets.lastDab else null
        // DAB status: "<mode> <rate> Hz|frame f aac a rs r|snr s|<dynamic label>"
        val ds = if (dab != null) DabNative.playStatus().split("|", limit = 4) else emptyList()
        if (dab != null) {
            setIfChanged(freqView, dab.name)
            setIfChanged(psView, "DAB  ·  ${dab.ensemble}  ·  ${dab.channel}")
            rtView.setText(ds.getOrElse(3) { "" }.trim())
        } else {
            if (!freqView.text.startsWith(formatMhz(currentFreq()) + "  ")) freqView.text = android.text.SpannableStringBuilder(formatMhz(currentFreq())).apply {
                val s = length
                append("  MHz")
                setSpan(android.text.style.RelativeSizeSpan(28f / 48f), s, length, 0)
                setSpan(android.text.style.ForegroundColorSpan(Color.rgb(200, 200, 200)), s, length, 0)
            }
            setIfChanged(psView, rx.rds.ps.trim().ifEmpty { " " })
            rtView.setText(rx.rds.rt.trim())
        }
        // Build 45: live signal mark; every 5 s it also updates the mark in the station lists
        val mark = RadioEngine.liveMark
        meter.mark = if (Scanner.busy || RadioEngine.state != RadioEngine.State.PLAYING) -1 else mark
        if (mark >= 0 && !Scanner.busy && RadioEngine.state == RadioEngine.State.PLAYING &&
            System.currentTimeMillis() - lastMarkSave >= 5000) {
            lastMarkSave = System.currentTimeMillis()
            val playingDab = RadioEngine.dabStation
            if (playingDab != null) presets.setDabMarks(mapOf(playingDab.freqHz to mark))
            else presets.setFmMarks(mapOf(RadioEngine.frequencyHz to mark))
        }
        val st = RadioEngine.state
        val what = when {
            RadioEngine.taActive -> "TRAFFIC ANNOUNCEMENT"
            RadioEngine.standby -> "TA standby (muted)"
            st == RadioEngine.State.PAUSED -> "Paused"
            else -> "Playing"
        }
        setIfChanged(statusView, when {
            Scanner.retryText.isNotEmpty() && Scanner.busy -> Scanner.retryText
            busyText.isNotEmpty() && Scanner.busy -> busyText
            Scanner.busy -> "Busy (seek/scan running)"
            st == RadioEngine.State.ERROR -> "Error: ${RadioEngine.error}"
            st == RadioEngine.State.STOPPED -> "Stopped: tap a preset or FM / DAB to play"
            st == RadioEngine.State.CONNECTING -> "Connecting to the SDR dongle…"
            dab != null -> "DAB  ·  $what  ·  " + io.github.carrisma1978.carpiradio.dab.shortMode(ds.getOrElse(0) { "" }) +
                (if (RadioEngine.dabTp) "  ·  TP" else "")
            else -> "FM  ·  $what  ·  " + (if (rx.stereo && rx.stereoAllowed) "Stereo" else "Mono") +
                (if (rx.rds.tp) "  ·  TP" else "")
        })
        // DAB picture: slideshow of the station playing, else its saved logo
        val img = when {
            dab == null -> null
            RadioEngine.dabStation?.let { it.sid == dab.sid && it.channel == dab.channel } == true ->
                io.github.carrisma1978.carpiradio.dab.DabImages.current()
            else -> io.github.carrisma1978.carpiradio.dab.DabImages.logoFor(dab.sid)
        }
        if (img !== shownImage) {
            shownImage = img
            imageView.setImageBitmap(img)
            imageView.visibility = if (img != null) View.VISIBLE else View.GONE
        }
        // With a picture: text top left beside it. FM or no picture: all text centred.
        val centred = img == null
        val g = if (centred) Gravity.CENTER_HORIZONTAL else Gravity.START
        textBox.gravity = if (centred) Gravity.CENTER_HORIZONTAL else Gravity.START
        for (v in listOf(freqView, psView, statusView)) v.gravity = g
        rtView.centred = true            // build 68: centred when it fits, else left + scrolling
        // FM / no picture: text centred on the screen (meter left, buttons right)
        textBox.setPadding(if (centred) dp(56) else 0, 0, if (centred) dp(100) else dp(92), 0)
        fitText(freqView, 48f); fitText(psView, 28f); fitText(statusView, 16f)
        val rtPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 20f * textScale, resources.displayMetrics)
        rtView.setTextSizePx(rtPx)

        // FM / DAB switch and TA button (TA flashes during an announcement)
        val r = dp(10).toFloat()
        styleSide(fmButton, dab == null, floatArrayOf(r, r, r, r, r, r, r, r))
        styleSide(dabButton, dab != null, floatArrayOf(r, r, r, r, r, r, r, r))
        val taLit = presets.taEnabled && (!RadioEngine.taActive || (System.currentTimeMillis() / 500) % 2 == 0L)
        styleSide(taButton, taLit, floatArrayOf(r, r, r, r, r, r, r, r))
        main.removeCallbacks(flash)
        if (RadioEngine.taActive) main.postDelayed(flash, 500)

        for (i in presetButtons.indices) {
            val b = presetButtons[i]
            var on = false
            if (dab != null) {
                val p = presets.dab(i)
                if (p == null) setPresetLabel(b, "DAB ${i + 1}", "") else setPresetLabel(b, null, p.name.trim())
                on = p != null && p.sid == dab.sid && p.channel == dab.channel
                b.setTextColor(if (on) AMBER else if (p == null) DIM else Color.WHITE)
            } else {
                val f = presets.get(i)
                val name = presets.name(i)
                setPresetLabel(b, if (f == 0) "FM ${i + 1}" else formatMhz(f), if (f == 0) "" else name.trim())
                on = f == currentFreq() && f > 0
                b.setTextColor(if (on) AMBER else if (f == 0) DIM else Color.WHITE)
            }
            b.background = ColorDrawable(if (on) Color.rgb(90, 70, 0) else BTN)   // build 65: grid, fill only
        }
    }
}
