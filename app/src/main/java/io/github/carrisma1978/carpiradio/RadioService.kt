package io.github.carrisma1978.carpiradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast

/**
 * Foreground service: keeps the radio playing when the app is in the background, owns the
 * MediaSession (media keys, steering-wheel controls, the CarPiHAT script's pause/play) and
 * audio focus, and runs traffic-announcement (TA) standby:
 *
 *  - another app (e.g. Poweramp) takes the audio, TA on and the station has TP:
 *      radio muted, dongle keeps running (RDS only) = "TA standby"
 *  - TA flag goes on in standby: transient audio focus (Poweramp pauses), announcement plays,
 *      banner shown; TA off again: muted, focus given back (Poweramp resumes)
 *  - TA off (or no TP): radio stops and the dongle is released
 */
class RadioService : Service() {

    companion object {
        const val ACTION_START = "io.github.carrisma1978.carpiradio.START"
        const val ACTION_STOP = "io.github.carrisma1978.carpiradio.STOP"
        const val EXTRA_FREQ = "freq"
        /** Set when another app took the audio and the radio stopped; MainActivity restarts it on return. */
        @Volatile var stoppedByOtherApp = false
        private const val CHANNEL_ID = "radio"
        private const val TRAFFIC_CHANNEL_ID = "traffic"
        private const val NOTIF_ID = 1
        private const val TRAFFIC_NOTIF_ID = 2

        fun start(context: Context, freqHz: Int) {
            val i = Intent(context, RadioService::class.java).setAction(ACTION_START).putExtra(EXTRA_FREQ, freqHz)
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RadioService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var session: MediaSession
    private lateinit var audioManager: AudioManager
    private lateinit var focusRequest: AudioFocusRequest
    private lateinit var taFocusRequest: AudioFocusRequest
    private lateinit var presets: Presets
    private val main = Handler(Looper.getMainLooper())
    private var resumeOnFocusGain = false
    /** A TA was interrupted (e.g. phone call): ignore it until the TA flag clears. */
    private var taSuppressed = false
    private var lastTitle = ""
    private var lastText = ""
    private var lastState = -1
    private var lastArt = -1

    private val listener: () -> Unit = { main.post { refresh() } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        RadioEngine.appContext = applicationContext
        super.onCreate()
        presets = Presets(this)
        io.github.carrisma1978.carpiradio.dab.DabImages.init(java.io.File(filesDir, "logos"))
        audioManager = getSystemService(AudioManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Radio", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(TRAFFIC_CHANNEL_ID, "Traffic announcements",
            NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })

        session = MediaSession(this, "CarPiRadio").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = stopRadio()
                override fun onSkipToNext() = step(+1)
                override fun onSkipToPrevious() = step(-1)
                override fun onFastForward() = seek(+1)
                override fun onRewind() = seek(-1)
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val ev = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                        ?: return super.onMediaButtonEvent(intent)
                    if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0)
                        Log.i(RadioEngine.TAG, "media key ${KeyEvent.keyCodeToString(ev.keyCode)}")
                    if (ev.keyCode == KeyEvent.KEYCODE_MEDIA_RECORD) {   // steering wheel Mode (long): FM <-> DAB
                        if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) switchBand()
                        return true
                    }
                    return super.onMediaButtonEvent(intent)
                }
            })
            setSessionActivity(PendingIntent.getActivity(this@RadioService, 0,
                Intent(this@RadioService, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            isActive = true
        }

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        resumeOnFocusGain = false
                        lostToOtherApp()
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        resumeOnFocusGain = RadioEngine.state == RadioEngine.State.PLAYING
                        pause(false)
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> RadioEngine.setDuck(true)
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        RadioEngine.setDuck(false)
                        if (resumeOnFocusGain) play()
                        resumeOnFocusGain = false
                    }
                }
            }
            .build()

        // Used only for traffic announcements while another app has the audio.
        taFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    if (RadioEngine.taActive) { taSuppressed = true; endTa(giveBackFocus = false) }
                }
            }
            .build()

        synchronized(RadioEngine.listeners) { RadioEngine.listeners.add(listener) }
        RadioEngine.leveller.enabled = presets.levelling
        RadioEngine.detailedLog = presets.detailedLog

        // Ignition off: the CarPiHAT script shuts Android down about 10 s later.
        val filter = android.content.IntentFilter(Intent.ACTION_SHUTDOWN)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(shutdownReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(shutdownReceiver, filter)
    }

    /**
     * Android is shutting down (ignition off): save the station to disk at once, so the
     * radio comes back on the same FM frequency or DAB station next time, and release the
     * dongle cleanly before the power goes.
     */
    private val shutdownReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (!RadioEngine.isRunning) return
            val dab = RadioEngine.dabStation
            val f = RadioEngine.frequencyHz
            presets.saveNow(f, dab)
            Log.i(RadioEngine.TAG, "shutdown: saved ${if (dab != null) "DAB ${dab.name}" else "FM ${formatMhz(f)}"}, stopping the radio")
            stopRadio()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopRadio(); return START_NOT_STICKY }
            else -> {
                startInForeground()
                val f = intent?.getIntExtra(EXTRA_FREQ, presets.lastFrequency) ?: presets.lastFrequency
                RadioEngine.receiver.stereoAllowed = !presets.forceMono
                if (RadioEngine.standby) leaveStandby()
                if (audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    RadioEngine.start(f)
                    RadioEngine.setPaused(false)
                } else {
                    Log.w(RadioEngine.TAG, "audio focus refused")
                    RadioEngine.start(f)
                    RadioEngine.setPaused(true)
                }
                refresh()
            }
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------ playback

    private fun play() {
        if (!RadioEngine.isRunning) {
            // USB permission for the dongle can only be asked from an activity.
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_AUTOSTART, true))
            return
        }
        if (RadioEngine.standby) leaveStandby()
        audioManager.requestAudioFocus(focusRequest)
        RadioEngine.setPaused(false)
        refresh()
    }

    private fun pause(abandonFocus: Boolean = true) {
        RadioEngine.setPaused(true)
        if (abandonFocus) audioManager.abandonAudioFocusRequest(focusRequest)
        refresh()
    }

    private fun step(dir: Int) {
        if (Scanner.dabStarting && Scanner.interruptDabPlay { main.post { step(dir) } }) return
        if (Scanner.busy) return
        val dab = RadioEngine.dabStation
        if (dab != null) {                       // DAB: next / previous DAB preset
            val next = presets.dabNeighbour(dab, dir) ?: return
            Log.i(RadioEngine.TAG, "media key ${if (dir > 0) "next" else "previous"}: DAB ${next.name}")
            Scanner.dabPlay(next) { err ->
                if (err == null) presets.lastDab = next else Scanner.dabFailText(next, err)?.let { toast(it) }
                main.post { refresh() }
            }
            return
        }
        val cur = RadioEngine.frequencyHz
        val next = presets.neighbour(cur, dir) ?: clampFm(cur + dir * Presets.STEP)
        RadioEngine.tune(next)
        presets.lastFrequency = next
        refresh()
    }

    /** Steering wheel Ch+/Ch- held: FM = seek, DAB = next / previous station in the DAB list. */
    private fun seek(dir: Int) {
        if (Scanner.dabStarting && Scanner.interruptDabPlay { main.post { seek(dir) } }) return
        if (Scanner.busy || !RadioEngine.isRunning) return
        val dab = RadioEngine.dabStation
        if (dab != null) {
            val next = presets.dabListNeighbour(dab, dir) ?: return
            Log.i(RadioEngine.TAG, "media key ${if (dir > 0) "fast-forward" else "rewind"}: DAB list ${next.name}")
            Scanner.dabPlay(next) { err ->
                if (err == null) presets.lastDab = next else Scanner.dabFailText(next, err)?.let { toast(it) }
                main.post { refresh() }
            }
            return
        }
        Log.i(RadioEngine.TAG, "media key ${if (dir > 0) "fast-forward" else "rewind"}: seek")
        Scanner.seek(dir, presets.scanFloor.takeIf { !it.isNaN() }) { f ->
            main.post {
                if (f != null) presets.lastFrequency = f else toast("No station found")
                refresh()
            }
        }
    }

    /** Steering wheel Mode held: FM <-> DAB (DAB = the last DAB station played). */
    private fun switchBand() {
        if (Scanner.busy || !RadioEngine.isRunning) return
        if (RadioEngine.dabStation != null) {
            Log.i(RadioEngine.TAG, "media key band: FM")
            presets.lastDab = null
            RadioEngine.leaveDab()
            presets.lastFrequency = RadioEngine.frequencyHz
            refresh()
            return
        }
        val st = presets.dabRecent ?: (0 until Presets.COUNT).firstNotNullOfOrNull { presets.dab(it) }
            ?: presets.dabStations.firstOrNull()
        if (st == null) { toast("No DAB stations yet: scan DAB first"); return }
        Log.i(RadioEngine.TAG, "media key band: DAB ${st.name}")
        Scanner.dabPlay(st) { err ->
            if (err == null) presets.lastDab = st else Scanner.dabFailText(st, err)?.let { toast(it) }
            main.post { refresh() }
        }
    }

    private fun stopRadio() {
        Scanner.cancel()
        hideTrafficBanner()
        RadioEngine.stop()     // releases the dongle
        audioManager.abandonAudioFocusRequest(taFocusRequest)
        audioManager.abandonAudioFocusRequest(focusRequest)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------ TA standby

    /** Another app took the audio for good. */
    private fun lostToOtherApp() {
        if (!RadioEngine.isRunning) return
        val dab = RadioEngine.dabStation
        if (dab != null) {
            if (presets.taEnabled && RadioEngine.dabTp && !Scanner.busy) {
                // DAB TA standby: keep decoding, muted, until a traffic announcement (FIG 0/19)
                RadioEngine.standby = true
                RadioEngine.setMuted(true)
                RadioEngine.setPaused(false)
                toast("Radio muted: DAB TA standby")
                Log.i(RadioEngine.TAG, "DAB TA standby on ${dab.name}")
                refresh()
                return
            }
            // presets.lastDab is kept, so coming back brings the same DAB station back.
            Log.i(RadioEngine.TAG, "audio focus lost in DAB: radio stopped (ta=${presets.taEnabled} tp=${RadioEngine.dabTp})")
            toast(if (presets.taEnabled) "Radio stopped (this DAB station has no traffic announcements)" else "Radio stopped")
            stopRadio()
            stoppedByOtherApp = true
            return
        }
        val rds = RadioEngine.receiver.rds
        if (presets.taEnabled && rds.tp && !Scanner.busy) {
            RadioEngine.standby = true
            RadioEngine.receiver.rdsOnly = true
            RadioEngine.setMuted(true)
            RadioEngine.setPaused(false)
            toast("Radio muted: TA standby")
            Log.i(RadioEngine.TAG, "TA standby on ${formatMhz(RadioEngine.frequencyHz)}")
            refresh()
        } else {
            if (presets.taEnabled && !rds.tp) toast("Radio stopped (this station has no traffic info)")
            stopRadio()
            stoppedByOtherApp = true
        }
    }

    private fun leaveStandby() {
        if (RadioEngine.taActive) endTa(giveBackFocus = true)
        RadioEngine.standby = false
        RadioEngine.receiver.rdsOnly = false
        RadioEngine.setMuted(false)
        taSuppressed = false
    }

    private fun startTa() {
        val granted = audioManager.requestAudioFocus(taFocusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!granted) { taSuppressed = true; return }
        RadioEngine.taActive = true
        RadioEngine.receiver.rdsOnly = false
        val sub = RadioEngine.dabTaSubCh
        if (RadioEngine.dabStation != null && sub >= 0) {
            // announcement on another subchannel (e.g. a sister service): decode that one meanwhile
            io.github.carrisma1978.carpiradio.dab.DabNative.switchAudio(sub)
        }
        RadioEngine.setMuted(false)
        showTrafficBanner()
        Log.i(RadioEngine.TAG, "TA started" + if (RadioEngine.dabStation != null) " (DAB, subchannel $sub)" else "")
    }

    private fun endTa(giveBackFocus: Boolean) {
        RadioEngine.taActive = false
        RadioEngine.receiver.rdsOnly = true
        RadioEngine.setMuted(true)
        if (RadioEngine.dabStation != null) io.github.carrisma1978.carpiradio.dab.DabNative.switchAudio(-1)
        hideTrafficBanner()
        if (giveBackFocus) audioManager.abandonAudioFocusRequest(taFocusRequest)
        Log.i(RadioEngine.TAG, "TA ended")
    }

    private fun checkTa() {
        if (!RadioEngine.standby) return
        if (!presets.taEnabled || !RadioEngine.isRunning) { stopRadio(); return }
        val ta = if (RadioEngine.dabStation != null) RadioEngine.dabTa else RadioEngine.receiver.rds.ta
        if (!ta) taSuppressed = false
        if (ta && !RadioEngine.taActive && !taSuppressed) startTa()
        else if (!ta && RadioEngine.taActive) endTa(giveBackFocus = true)
    }

    /** Centre-screen pop-up over any app during a traffic announcement (needs "Display over
     *  other apps"); without that permission the heads-up notification is used instead. */
    private var taPopup: android.view.View? = null

    private fun showTaPopup(station: String): Boolean {
        if (taPopup != null) return true
        if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this)) {
            Log.i(RadioEngine.TAG, "TA pop-up: no 'display over other apps' permission, using the notification")
            return false
        }
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val amber = android.graphics.Color.rgb(255, 176, 0)
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(dp(32), dp(20), dp(32), dp(20))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.argb(240, 16, 18, 22))
                setStroke(dp(3), amber); cornerRadius = dp(16).toFloat()
            }
            // Build 42: one line, shrunk to fit the box (build 41 cut it to "TRAFFIC ANN")
            addView(android.widget.TextView(this@RadioService).apply {
                text = "TRAFFIC ANNOUNCEMENT"; setTextColor(amber); textSize = 32f; maxLines = 1
                typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = android.view.Gravity.CENTER
                setAutoSizeTextTypeUniformWithConfiguration(14, 32, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
            addView(android.widget.TextView(this@RadioService).apply {
                text = station; setTextColor(android.graphics.Color.WHITE); textSize = 26f; maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER; setPadding(0, dp(6), 0, dp(14))
            }, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(android.widget.Button(this@RadioService).apply {
                text = "Skip"; textSize = 22f; isAllCaps = false
                setOnClickListener {
                    Log.i(RadioEngine.TAG, "TA skipped by the user")
                    taSuppressed = true
                    if (RadioEngine.taActive) endTa(giveBackFocus = true) else hideTrafficBanner()
                }
            }, android.widget.LinearLayout.LayoutParams(dp(220), dp(64)))
        }
        // fixed width so the heading always has room: 640 dp, or the screen less a margin
        val width = minOf(dp(640), resources.displayMetrics.widthPixels - dp(48))
        val lp = android.view.WindowManager.LayoutParams(
            width,
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") android.view.WindowManager.LayoutParams.TYPE_PHONE,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT).apply { gravity = android.view.Gravity.CENTER }
        return try {
            getSystemService(android.view.WindowManager::class.java).addView(box, lp)
            taPopup = box
            true
        } catch (e: Exception) {
            Log.w(RadioEngine.TAG, "TA pop-up failed: ${e.message}")
            false
        }
    }

    private fun hideTaPopup() {
        taPopup?.let { v ->
            try { getSystemService(android.view.WindowManager::class.java).removeView(v) } catch (_: Exception) {}
        }
        taPopup = null
    }

    private fun showTrafficBanner() {
        val ps = RadioEngine.dabStation?.name
            ?: RadioEngine.receiver.rds.ps.trim().ifEmpty { "FM " + formatMhz(RadioEngine.frequencyHz) }
        if (showTaPopup(ps)) return
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, TRAFFIC_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Traffic: $ps")
            .setContentText("Traffic announcement - your music will resume afterwards")
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_NAVIGATION)
            .build()
        getSystemService(NotificationManager::class.java).notify(TRAFFIC_NOTIF_ID, n)
    }

    private fun hideTrafficBanner() {
        hideTaPopup()
        getSystemService(NotificationManager::class.java).cancel(TRAFFIC_NOTIF_ID)
    }

    private fun toast(msg: String) = main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    // ------------------------------------------------------------------ notification / session

    private fun startInForeground() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun titleText(): Pair<String, String> {
        val dab = RadioEngine.dabStation
        if (dab != null) {
            // DAB: station name, and the DLS (DAB radio text) as the second line
            val dls = io.github.carrisma1978.carpiradio.dab.DabNative.playStatus()
                .split("|", limit = 4).getOrElse(3) { "" }.trim()
            val text = when {
                RadioEngine.taActive -> "Traffic announcement"
                RadioEngine.standby -> "DAB TA standby (muted)"
                else -> dls.ifEmpty { dab.ensemble }
            }
            return "${dab.name}  (DAB)" to text
        }
        val rds = RadioEngine.receiver.rds
        val freq = formatMhz(RadioEngine.frequencyHz) + " MHz"
        val ps = rds.ps.trim()
        val title = if (ps.isNotEmpty()) "$ps  ($freq)" else "FM $freq"
        val text = when {
            RadioEngine.taActive -> "Traffic announcement"
            RadioEngine.standby -> "TA standby (muted)"
            else -> rds.rt
        }
        return title to text
    }

    private fun refresh() {
        checkTa()
        val st = when {
            RadioEngine.standby && !RadioEngine.taActive -> PlaybackState.STATE_PAUSED
            else -> when (RadioEngine.state) {
                RadioEngine.State.PLAYING -> PlaybackState.STATE_PLAYING
                RadioEngine.State.PAUSED -> PlaybackState.STATE_PAUSED
                RadioEngine.State.CONNECTING -> PlaybackState.STATE_CONNECTING
                RadioEngine.State.ERROR -> PlaybackState.STATE_ERROR
                RadioEngine.State.STOPPED -> PlaybackState.STATE_STOPPED
            }
        }
        val (title, text) = titleText()
        if (st != lastState) {
            session.setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND)
                .setState(st, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build())
            lastState = st
        }
        val artVer = io.github.carrisma1978.carpiradio.dab.DabImages.version
        if (title != lastTitle || text != lastText || artVer != lastArt) {
            // DAB: station logo (else the slide) as the artwork
            val art = if (RadioEngine.dabStation != null) io.github.carrisma1978.carpiradio.dab.DabImages.let { it.logo ?: it.slide } else null
            session.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, text)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "CarPi Radio")
                .apply { if (art != null) putBitmap(MediaMetadata.METADATA_KEY_ART, art) }
                .build())
            lastTitle = title; lastText = text; lastArt = artVer
            if (RadioEngine.isRunning) {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
            }
        }
        if (RadioEngine.state == RadioEngine.State.STOPPED || RadioEngine.state == RadioEngine.State.ERROR) {
            if (!RadioEngine.isRunning) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
    }

    private fun buildNotification(): Notification {
        val (title, text) = titleText()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .apply {
                val art = if (RadioEngine.dabStation != null) io.github.carrisma1978.carpiradio.dab.DabImages.let { it.logo ?: it.slide } else null
                if (art != null) setLargeIcon(art)
            }
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken))
            .build()
    }

    override fun onDestroy() {
        try { unregisterReceiver(shutdownReceiver) } catch (_: Exception) {}
        synchronized(RadioEngine.listeners) { RadioEngine.listeners.remove(listener) }
        hideTrafficBanner()
        RadioEngine.stop()
        session.isActive = false
        session.release()
        super.onDestroy()
    }
}
