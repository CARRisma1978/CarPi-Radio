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
import android.graphics.drawable.GradientDrawable
import android.net.Uri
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
 * Test screen (the proper car layout comes later - see the layout options step):
 * frequency, RDS, seek/fine tune, 12 presets on two pages, scan, station list, options, exit.
 */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_AUTOSTART = "autostart"
        private const val REQ_DRIVER = 1234
        private const val REQ_NOTIF = 1
        private const val REQ_IMPORT = 2
        private val BTN = Color.rgb(40, 44, 52)
        private val AMBER = Color.rgb(255, 196, 0)
    }

    private lateinit var presets: Presets
    private lateinit var root: LinearLayout
    private lateinit var freqView: TextView
    private lateinit var psView: TextView
    private lateinit var rtView: TextView
    /** DAB slideshow / station logo, left of the station text (hidden on FM). */
    private lateinit var imageView: ImageView
    private var shownImage: android.graphics.Bitmap? = null
    private lateinit var statusView: TextView
    private lateinit var playButton: Button
    private lateinit var pageButton: Button
    private val presetButtons = ArrayList<Button>()
    private var page = 0
    /** DAB station being tuned (shown instead of FM while it starts). */
    private var dabTuning: DabStation? = null
    /** Play presets.lastDab once the radio is connected (start-up in DAB mode). */
    private var resumeDab = false
    private var busyText = ""
    private val main = Handler(Looper.getMainLooper())
    private val listener: () -> Unit = { main.post { refresh() } }
    private val ticker = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        presets = Presets(this)
        io.github.carrisma1978.carpiradio.dab.DabImages.init(java.io.File(filesDir, "logos"))
        io.github.carrisma1978.carpiradio.dab.DabNative.logStatus()
        // DAB test dumps (dab.mp2 / dab.wav / dab.iq) are off; to turn them on again for a
        // test: DabNative.setDumpDir(getExternalFilesDir(null)!!.absolutePath)
        setContentView(buildUi())
        applyBackground()
        applyFullScreen()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        if (!RadioEngine.isRunning) startRadio()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTOSTART, false) && !RadioEngine.isRunning) {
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
        super.onPause()
    }

    /** Home (or Recents) pressed: the radio keeps playing - say so. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (RadioEngine.isRunning && RadioEngine.state == RadioEngine.State.PLAYING && !RadioEngine.muted) {
            Toast.makeText(this, "Radio still playing", Toast.LENGTH_SHORT).show()
        }
    }

    /** Back = radio off and the SDR driver released. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = exitRadio()

    private fun exitRadio() {
        Scanner.cancel()
        RadioService.stop(this)
        finish()
    }

    // ---------------------------------------------------------------- radio control

    private fun startRadio() {
        val f = presets.lastFrequency
        if (RadioEngine.isRunning) { RadioService.start(this, f); return }
        RadioService.stoppedByOtherApp = false
        resumeDab = presets.lastDab != null        // start-up in DAB if DAB was playing last
        statusView.text = "Starting SDR driver…"
        val i = Intent(Intent.ACTION_VIEW).setData(Uri.parse("iqsrc://-a 127.0.0.1 -p ${RadioEngine.PORT} -n 1"))
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_DRIVER)
        } catch (e: ActivityNotFoundException) {
            statusView.text = "SDR driver app (marto.rtl_tcp_andro) is not installed"
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_DRIVER -> {
                if (resultCode == RESULT_OK) {
                    Log.i(RadioEngine.TAG, "SDR driver started")
                    RadioService.start(this, presets.lastFrequency)
                } else {
                    val msg = data?.getStringExtra("detailed_exception_message")
                        ?: data?.getStringExtra("marto.rtl_tcp_andro.RtlTcpExceptionId")
                        ?: "no details"
                    Log.e(RadioEngine.TAG, "SDR driver failed: $msg")
                    statusView.text = "SDR driver could not start: $msg\nIs the Nooelec plugged in? Tap Play to retry."
                }
            }
            REQ_IMPORT -> if (resultCode == RESULT_OK) data?.data?.let { importCfg(it) }
        }
    }

    private fun tuneTo(hz: Int) {
        Log.i(RadioEngine.TAG, "tuneTo ${hz / 1e6} MHz busy=${Scanner.busy} running=${RadioEngine.isRunning} state=${RadioEngine.state}")
        if (Scanner.busy) {
            Toast.makeText(this, "Busy: seek/scan still running", Toast.LENGTH_SHORT).show()
            return
        }
        val f = clampFm(hz)
        presets.lastFrequency = f
        presets.lastDab = null; resumeDab = false
        if (RadioEngine.isRunning) RadioEngine.tune(f) else startRadio()
        refresh()
    }

    private fun togglePlay() {
        when {
            !RadioEngine.isRunning -> startRadio()
            RadioEngine.standby || RadioEngine.state == RadioEngine.State.PAUSED ->
                RadioService.start(this, RadioEngine.frequencyHz)
            else -> RadioEngine.setPaused(true)
        }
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
                text = "No DAB stations yet. Tap Scan DAB (takes about 4 minutes)."
                setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            })
        }
        val playing = RadioEngine.dabStation
        for (st in list) {
            box.addView(Button(this).apply {
                isAllCaps = false
                text = "${st.name}   ·   ${st.ensemble} (${st.channel})"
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
            .setNegativeButton("Scan DAB") { _, _ -> startDabScan() }
            .setNeutralButton("FM") { _, _ ->
                if (RadioEngine.dabStation != null && !Scanner.busy) {
                    presets.lastDab = null; RadioEngine.leaveDab(); refresh()
                }
            }
            .setPositiveButton("Close", null)
            .create()
        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.9).toInt(),
            (resources.displayMetrics.heightPixels * 0.9).toInt())
    }

    private fun playDab(st: DabStation) {
        if (!needRadio()) return
        if (Scanner.busy) { Toast.makeText(this, "Busy: still tuning", Toast.LENGTH_SHORT).show(); return }
        busyText = "Tuning DAB: ${st.name}…"
        dabTuning = st
        refresh()
        Scanner.dabPlay(st) { err ->
            if (err == null) presets.lastDab = st
            main.post {
                busyText = ""
                dabTuning = null
                if (err != null) Toast.makeText(this, "DAB: ${st.name} failed: $err", Toast.LENGTH_LONG).show()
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
                text = String.format("%6s  %-8s  %s%s", formatMhz(s.freqHz), s.ps.ifEmpty { "—" },
                    if (s.stereo) "stereo" else "mono  ", if (s.tp) "  TP" else "")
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
            text = "Traffic announcements (TA)"
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isChecked = presets.taEnabled
            setOnCheckedChangeListener { _, on -> presets.taEnabled = on }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))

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

        box.addView(button("Allow traffic pop-up over other apps") {
            if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this)) {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    Toast.makeText(this, "Not available: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } else Toast.makeText(this, "Already allowed", Toast.LENGTH_SHORT).show()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)) })

        // TEST ONLY (build 44): screen refresh A/B test; remove after the test.
        // (The Simulate DAB TA button was removed in build 44; RadioEngine.simulateDabTa is kept.)
        box.addView(button("Screen refresh test (DAB, 4 min)") {
            if (RadioEngine.dabStation == null) Toast.makeText(this, "Play a DAB station first", Toast.LENGTH_SHORT).show()
            else if (refreshTestPhase >= 0) Toast.makeText(this, "Test already running", Toast.LENGTH_SHORT).show()
            else {
                Toast.makeText(this, "Close Options and leave the screen alone for 4 minutes", Toast.LENGTH_LONG).show()
                startRefreshTest()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
                .apply { topMargin = dp(12) }
        })

        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("Export radio.cfg") { exportCfg() })
            addView(button("Import radio.cfg") { pickImport() })
        })

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Options")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done", null)
            .show()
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

    /** Writes Download/radio.cfg (overwrites the copy this app saved before). */
    private fun exportCfg() {
        if (Build.VERSION.SDK_INT < 29) { Toast.makeText(this, "Needs Android 10 or later", Toast.LENGTH_SHORT).show(); return }
        try {
            val text = presets.exportText()
            val resolver = contentResolver
            val coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            var uri: Uri? = null
            resolver.query(coll, arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                arrayOf("radio.cfg", Environment.DIRECTORY_DOWNLOADS + "/"), null)?.use { c ->
                if (c.moveToFirst()) uri = Uri.withAppendedPath(coll, c.getLong(0).toString())
            }
            if (uri == null) {
                uri = resolver.insert(coll, ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, "radio.cfg")
                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                })
            }
            val u = uri ?: throw IllegalStateException("could not create the file")
            resolver.openOutputStream(u, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            var name = "radio.cfg"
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
        views.forEach { addView(it) }
    }

    private fun buildUi(): View {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        freqView = TextView(this).apply {
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 56f)
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        }
        psView = TextView(this).apply {
            setTextColor(AMBER); setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER
        }
        rtView = TextView(this).apply {
            setTextColor(Color.rgb(200, 200, 200)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        }
        statusView = TextView(this).apply {
            setTextColor(Color.rgb(130, 140, 150)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
        }
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = false
            visibility = View.GONE
        }
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(freqView); addView(psView); addView(rtView); addView(statusView)
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(imageView, LinearLayout.LayoutParams(dp(240), dp(180)).apply { setMargins(0, dp(4), dp(12), dp(4)) })
            addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })

        root.addView(row(
            button("◀◀ Seek") { seek(-1) },
            button("− 0.1") { tuneTo(currentFreq() - Presets.STEP) },
            button("+ 0.1") { tuneTo(currentFreq() + Presets.STEP) },
            button("Seek ▶▶") { seek(+1) },
        ))

        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (slot in 0 until Presets.PAGE) {
            val b = button("") {
                val i = page * Presets.PAGE + slot
                if (RadioEngine.dabStation != null) {
                    val st = presets.dab(i)
                    Log.i(RadioEngine.TAG, "dab preset ${i + 1} tapped: ${st?.name ?: "empty"}")
                    if (st != null) { if (!Scanner.busy) playDab(st) }
                    else Toast.makeText(this, "Long-press to save the current DAB station here", Toast.LENGTH_SHORT).show()
                    return@button
                }
                val f = presets.get(i)
                Log.i(RadioEngine.TAG, "preset ${i + 1} tapped: stored=${f / 1e6} MHz name='${presets.name(i)}'")
                if (f > 0) tuneTo(f) else Toast.makeText(this, "Long-press to save the current station here", Toast.LENGTH_SHORT).show()
            }
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            b.setOnLongClickListener {
                val i = page * Presets.PAGE + slot
                val dab = RadioEngine.dabStation
                if (dab != null) {
                    presets.setDab(i, dab)
                    Log.i(RadioEngine.TAG, "dab preset ${i + 1} saved: ${dab.name} ${dab.channel} ${Integer.toHexString(dab.sid)}")
                    Toast.makeText(this, "Saved to DAB preset ${i + 1}", Toast.LENGTH_SHORT).show()
                    refresh(); return@setOnLongClickListener true
                }
                presets.set(i, currentFreq())
                presets.setName(i, RadioEngine.receiver.rds.ps.trim())
                Toast.makeText(this, "Saved to preset ${i + 1}", Toast.LENGTH_SHORT).show()
                refresh(); true
            }
            presetButtons.add(b)
            presetRow.addView(b)
        }
        pageButton = button("") { page = 1 - page; refresh() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            layoutParams = LinearLayout.LayoutParams(0, dp(68), 0.7f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
        }
        presetRow.addView(pageButton)
        root.addView(presetRow)

        playButton = button("Pause") { togglePlay() }
        root.addView(row(
            playButton,
            button("Scan") { startScan() },
            button("List") { showStationList() },
            button("DAB") { showDab() },
            button("Options") { showOptions() },
            button("Exit") { exitRadio() },
        ))
        refresh()
        return root
    }

    private fun currentFreq() = if (RadioEngine.isRunning) RadioEngine.frequencyHz else presets.lastFrequency

    // ---- TEST ONLY (build 44): does the once-a-second screen refresh disturb DAB? ----
    // 8 phases of 30 s, alternating refresh ON / OFF (OFF: refresh() draws nothing, so the
    // screen picture does not change at all). FIB CRC failures and SNR are logged per phase.
    private var refreshTestPhase = -1
    private var uiFrozen = false
    private var phaseStart = IntArray(3)
    private var phaseSnrSum = 0.0
    private var phaseSnrN = 0
    private val testOk = IntArray(2)
    private val testBad = IntArray(2)
    private val testSnr = DoubleArray(2)
    private val REFRESH_PHASES = 8
    private val PHASE_S = 30
    private var testSecs = 0

    private val refreshTestTick = object : Runnable {
        override fun run() {
            if (refreshTestPhase < 0) return
            if (RadioEngine.dabStation == null) {
                Log.i(RadioEngine.TAG, "refresh test aborted (DAB stopped)")
                refreshTestPhase = -1; uiFrozen = false; refresh(); return
            }
            val c = DabNative.fibCounts()
            phaseSnrSum += c[2] / 10.0; phaseSnrN++
            testSecs++
            if (testSecs >= PHASE_S) {
                testSecs = 0
                val on = !uiFrozen
                val ok = c[0] - phaseStart[0]
                val bad = c[1] - phaseStart[1]
                val snr = if (phaseSnrN > 0) phaseSnrSum / phaseSnrN else 0.0
                val k = if (on) 0 else 1
                if (ok >= 0 && bad >= 0) { testOk[k] += ok; testBad[k] += bad }
                testSnr[k] += snr
                Log.i(RadioEngine.TAG, "refresh test phase %d refresh %s: fib %d/%d (%.1f%% bad) snr %.1f".format(
                    refreshTestPhase + 1, if (on) "ON " else "OFF", ok, bad, 100.0 * bad / maxOf(1, ok + bad), snr))
                refreshTestPhase++
                if (refreshTestPhase >= REFRESH_PHASES) {
                    fun pct(i: Int) = 100.0 * testBad[i] / maxOf(1, testOk[i] + testBad[i])
                    val half = REFRESH_PHASES / 2
                    Log.i(RadioEngine.TAG, "refresh test result: ON %.1f%% bad snr %.1f | OFF %.1f%% bad snr %.1f".format(
                        pct(0), testSnr[0] / half, pct(1), testSnr[1] / half))
                    refreshTestPhase = -1; uiFrozen = false; refresh()
                    Toast.makeText(this@MainActivity, "Screen refresh test finished", Toast.LENGTH_LONG).show()
                    return
                }
                uiFrozen = !uiFrozen
                if (!uiFrozen) refresh()
                phaseStart = c; phaseSnrSum = 0.0; phaseSnrN = 0
            }
            main.postDelayed(this, 1000)
        }
    }

    private fun startRefreshTest() {
        Log.i(RadioEngine.TAG, "refresh test start: ${RadioEngine.dabStation?.name}, $REFRESH_PHASES x $PHASE_S s, ON first")
        testOk.fill(0); testBad.fill(0); testSnr.fill(0.0)
        uiFrozen = false
        phaseStart = DabNative.fibCounts(); phaseSnrSum = 0.0; phaseSnrN = 0
        refreshTestPhase = 0; testSecs = 0
        main.removeCallbacks(refreshTestTick)
        main.postDelayed(refreshTestTick, 1000)
    }

    private fun refresh() {
        if (!::freqView.isInitialized) return
        if (uiFrozen) return            // TEST: refresh test OFF phase
        val rx = RadioEngine.receiver
        if (resumeDab && RadioEngine.state == RadioEngine.State.PLAYING && !Scanner.busy) {
            resumeDab = false
            presets.lastDab?.let { Log.i(RadioEngine.TAG, "resume DAB ${it.name}"); playDab(it) }
        }
        val dab = RadioEngine.dabStation ?: dabTuning ?: if (resumeDab) presets.lastDab else null
        // DAB status: "<mode> <rate> Hz|frame f aac a rs r|snr s|<dynamic label>"
        val ds = if (dab != null) DabNative.playStatus().split("|", limit = 4) else emptyList()
        if (dab != null) {
            freqView.text = dab.name
            psView.text = "DAB  ·  ${dab.ensemble}  ·  ${dab.channel}"
            rtView.text = ds.getOrElse(3) { "" }.ifEmpty { " " }
        } else {
            freqView.text = formatMhz(currentFreq()) + " MHz"
            psView.text = rx.rds.ps.trim().ifEmpty { " " }
            rtView.text = rx.rds.rt.ifEmpty { " " }
        }
        val st = RadioEngine.state
        statusView.text = when {
            Scanner.retryText.isNotEmpty() && Scanner.busy -> Scanner.retryText
            busyText.isNotEmpty() && Scanner.busy -> busyText
            Scanner.busy -> "Busy (seek/scan running)"
            st == RadioEngine.State.ERROR -> "Error: ${RadioEngine.error}"
            st == RadioEngine.State.STOPPED -> "Stopped"
            st == RadioEngine.State.CONNECTING -> "Connecting to SDR driver…"
            dab != null -> String.format("DAB  ·  %s  ·  %s  ·  %s%s  ·  CPU %.0f%%",
                when {
                    RadioEngine.taActive -> "TRAFFIC ANNOUNCEMENT"
                    RadioEngine.standby -> "TA standby (muted)"
                    st == RadioEngine.State.PAUSED -> "Paused"
                    else -> "Playing"
                },
                ds.getOrElse(0) { "" }.ifBlank { "starting…" }, ds.getOrElse(1) { "" },
                when {
                    !RadioEngine.dabTp -> ""
                    presets.taEnabled -> "  ·  TP  ·  TA on"
                    else -> "  ·  TP  ·  TA off"
                },
                RadioEngine.cpuLoad * 100)
            else -> {
                val what = when {
                    RadioEngine.taActive -> "TRAFFIC ANNOUNCEMENT"
                    RadioEngine.standby -> "TA standby (muted)"
                    st == RadioEngine.State.PAUSED -> "Paused"
                    else -> "Playing"
                }
                val traffic = when {
                    !rx.rds.tp -> ""
                    presets.taEnabled -> "  ·  TP  ·  TA on"
                    else -> "  ·  TP  ·  TA off"
                }
                String.format("%s  ·  %s  ·  RDS %s%s  ·  CPU %.0f%%", what,
                    if (rx.stereo && rx.stereoAllowed) "Stereo" else "Mono",
                    if (rx.rds.synced) "✓" else "–", traffic, RadioEngine.cpuLoad * 100)
            }
        }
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
        playButton.text = if (st == RadioEngine.State.PLAYING && !RadioEngine.standby) "Pause" else "Play"
        pageButton.text = "Page\n${page + 1}/2"
        for (slot in presetButtons.indices) {
            val i = page * Presets.PAGE + slot
            if (dab != null) {
                val p = presets.dab(i)
                presetButtons[slot].text = if (p == null) "DAB ${i + 1}\n—" else "${p.name}\nDAB ${p.channel}"
                presetButtons[slot].setTextColor(
                    if (p != null && p.sid == dab.sid && p.channel == dab.channel) AMBER else Color.WHITE)
                continue
            }
            val f = presets.get(i)
            val name = presets.name(i)
            presetButtons[slot].text = when {
                f == 0 -> "${i + 1}\n—"
                name.isNotEmpty() -> "$name\n${formatMhz(f)}"
                else -> "${i + 1}\n${formatMhz(f)}"
            }
            presetButtons[slot].setTextColor(if (f == currentFreq() && f > 0) AMBER else Color.WHITE)
        }
    }
}
