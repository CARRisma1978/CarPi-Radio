package io.github.carrisma1978.carpiradio

import android.content.Context

/**
 * Presets, settings and the scanned station list, stored in SharedPreferences.
 * Frequencies in Hz (0 = empty preset).
 */
class Presets(context: Context) {
    private val prefs = context.getSharedPreferences("radio", Context.MODE_PRIVATE)

    companion object {
        const val COUNT = 12
        const val PAGE = 6
        const val FM_MIN = 87_500_000
        const val FM_MAX = 108_000_000
        const val STEP = 100_000
        /** Charcoal, the colour the app always painted under its transparency. */
        const val DEFAULT_BACKGROUND = 0x101216
        /** Background choices in Options (dark, so the white/amber text stays readable). */
        val BACKGROUNDS = listOf(
            "Black" to 0x000000, "Charcoal" to 0x101216, "Slate" to 0x262C36, "Navy" to 0x0A1430,
            "Blue" to 0x143264, "Teal" to 0x003C40, "Green" to 0x10381C, "Maroon" to 0x3C0A10,
            "Purple" to 0x2C143C, "Brown" to 0x362414)
    }

    fun get(i: Int): Int = prefs.getInt("preset$i", 0)
    fun set(i: Int, hz: Int) = prefs.edit().putInt("preset$i", hz).apply()
    fun name(i: Int): String = prefs.getString("presetName$i", "") ?: ""
    fun setName(i: Int, n: String) = prefs.edit().putString("presetName$i", n).apply()
    fun anySet() = (0 until COUNT).any { get(it) > 0 }

    /** DAB presets: a separate set of 12, shown on the preset buttons while DAB plays. */
    fun dab(i: Int): io.github.carrisma1978.carpiradio.dab.DabStation? =
        io.github.carrisma1978.carpiradio.dab.DabStation.decode(prefs.getString("dabPreset$i", "") ?: "")
    fun setDab(i: Int, st: io.github.carrisma1978.carpiradio.dab.DabStation?) =
        prefs.edit().putString("dabPreset$i", st?.encode() ?: "").apply()

    /** Next (dir=+1) or previous DAB preset after [cur] (wraps); null if none stored. */
    fun dabNeighbour(cur: io.github.carrisma1978.carpiradio.dab.DabStation?, dir: Int): io.github.carrisma1978.carpiradio.dab.DabStation? {
        val list = (0 until COUNT).mapNotNull { dab(it) }.distinctBy { "${it.channel}|${it.sid}" }
        if (list.isEmpty()) return null
        val i = list.indexOfFirst { cur != null && it.channel == cur.channel && it.sid == cur.sid }
        if (i < 0) return list.first()
        return list[((i + dir) % list.size + list.size) % list.size]
    }

    /** DAB station playing when the radio last stopped (null = FM): played again at start-up. */
    var lastDab: io.github.carrisma1978.carpiradio.dab.DabStation?
        get() = io.github.carrisma1978.carpiradio.dab.DabStation.decode(prefs.getString("lastDab", "") ?: "")
        set(v) {
            val e = prefs.edit().putString("lastDab", v?.encode() ?: "")
            if (v != null) e.putString("dabRecent", v.encode())
            e.apply()
        }

    /** Last DAB station played (kept when FM plays): the DAB button goes back to it. */
    val dabRecent: io.github.carrisma1978.carpiradio.dab.DabStation?
        get() = io.github.carrisma1978.carpiradio.dab.DabStation.decode(prefs.getString("dabRecent", "") ?: "")

    var lastFrequency: Int
        get() = prefs.getInt("lastFreq", 97_700_000)
        set(v) = prefs.edit().putInt("lastFreq", v).apply()

    /** The "Display over other apps" explanation was shown once (traffic pop-up). */
    var overlayAsked: Boolean
        get() = prefs.getBoolean("overlayAsked", false)
        set(v) = prefs.edit().putBoolean("overlayAsked", v).apply()

    /** Traffic announcements (RDS TA) on/off. */
    var taEnabled: Boolean
        get() = prefs.getBoolean("ta", true)
        set(v) = prefs.edit().putBoolean("ta", v).apply()

    /**
     * Solid background colour (0xRRGGBB). Replaces the old transparency option: the
     * wallpaper showing through made the HDMI screen interfere with DAB (10 Dec).
     */
    var background: Int
        get() = prefs.getInt("background", DEFAULT_BACKGROUND)
        set(v) = prefs.edit().putInt("background", v and 0xFFFFFF).apply()

    /** Hide the status bar and the taskbar / navigation bar (swipe up from the bottom to show them). */
    var fullScreen: Boolean
        get() = prefs.getBoolean("fullScreen", false)
        set(v) = prefs.edit().putBoolean("fullScreen", v).apply()

    /** Detailed log (off by default): status every 5 s and scan details. */
    var detailedLog: Boolean
        get() = prefs.getBoolean("detailedLog", false)
        set(v) = prefs.edit().putBoolean("detailedLog", v).apply()

    /** Build 57: automatic volume levelling (on by default). */
    var levelling: Boolean
        get() = prefs.getBoolean("levelling", true)
        set(v) = prefs.edit().putBoolean("levelling", v).apply()

    /** Writes any settings still waiting to the disk now (before the app ends its process). */
    fun flush() { prefs.edit().commit() }

    /** Saves the station to come back to, written to disk at once (shutdown, Exit). */
    fun saveNow(freqHz: Int, dab: io.github.carrisma1978.carpiradio.dab.DabStation?) {
        val e = prefs.edit().putInt("lastFreq", freqHz)
        e.putString("lastDab", dab?.encode() ?: "")
        if (dab != null) e.putString("dabRecent", dab.encode())
        e.commit()
    }

    /** Next / previous station in the DAB list (scan order, wraps); first one if [cur] isn't in it. */
    fun dabListNeighbour(cur: io.github.carrisma1978.carpiradio.dab.DabStation?, dir: Int): io.github.carrisma1978.carpiradio.dab.DabStation? {
        val list = dabStations
        if (list.isEmpty()) return null
        val i = list.indexOfFirst { cur != null && it.sid == cur.sid && it.channel == cur.channel }
        return if (i < 0) list.first() else list[((i + dir) % list.size + list.size) % list.size]
    }

    var forceMono: Boolean
        get() = prefs.getBoolean("mono", false)
        set(v) = prefs.edit().putBoolean("mono", v).apply()

    /** Noise floor (dB) from the last full scan - makes seek more reliable. NaN = unknown. */
    var scanFloor: Float
        get() = prefs.getFloat("scanFloor", Float.NaN)
        set(v) = prefs.edit().putFloat("scanFloor", v).apply()

    /** Station list from the last full scan. */
    var stations: List<Scanner.Station>
        get() = (prefs.getString("stations", "") ?: "").split(";").mapNotNull { e ->
            val p = e.split("|")
            if (p.size < 5) null else try {
                Scanner.Station(p[0].toInt(), p[1].toFloat(), p[2] == "1", p[3] == "1", p[4])
            } catch (_: Exception) { null }
        }
        set(v) = prefs.edit().putString("stations", v.joinToString(";") {
            "${it.freqHz}|${it.level}|${if (it.stereo) 1 else 0}|${if (it.tp) 1 else 0}|${it.ps.replace("|", " ").replace(";", " ")}"
        }).apply()

    // Build 45: signal marks out of 10 (from the last scan, updated while a station plays).
    // FM per frequency, DAB per channel frequency (all services of a multiplex share it).
    private fun marks(key: String): MutableMap<Int, Int> =
        (prefs.getString(key, "") ?: "").split(",").mapNotNull { e ->
            val p = e.split(":"); if (p.size != 2) null else p[0].toIntOrNull()?.let { k -> p[1].toIntOrNull()?.let { k to it } }
        }.toMap().toMutableMap()
    private fun putMarks(key: String, m: Map<Int, Int>) =
        prefs.edit().putString(key, m.entries.joinToString(",") { "${it.key}:${it.value}" }).apply()
    fun fmMark(hz: Int): Int = marks("fmMarks")[hz] ?: -1
    fun dabMark(freqHz: Int): Int = marks("dabMarks")[freqHz] ?: -1
    fun setFmMarks(m: Map<Int, Int>) { val all = marks("fmMarks"); all.putAll(m); putMarks("fmMarks", all) }
    fun setDabMarks(m: Map<Int, Int>) { val all = marks("dabMarks"); all.putAll(m); putMarks("dabMarks", all) }

    /** DAB services from the last DAB scan. */
    var dabStations: List<io.github.carrisma1978.carpiradio.dab.DabStation>
        get() = (prefs.getString("dabStations", "") ?: "").split(";")
            .mapNotNull { io.github.carrisma1978.carpiradio.dab.DabStation.decode(it) }
        set(v) = prefs.edit().putString("dabStations", v.joinToString(";") { it.encode() }).apply()

    /** Next (dir=+1) or previous (dir=-1) stored preset after [current]; null if none stored. */
    fun neighbour(current: Int, dir: Int): Int? {
        val stored = (0 until COUNT).map { get(it) }.filter { it > 0 }.distinct().sorted()
        if (stored.isEmpty()) return null
        return if (dir > 0) stored.firstOrNull { it > current } ?: stored.first()
        else stored.lastOrNull { it < current } ?: stored.last()
    }

    // ------------------------------------------------------------------ CarPi-Radio.cfg

    fun exportText(): String = buildString {
        append("# CarPi Radio settings - plain text, one setting per line.\n")
        append("# Frequencies in MHz. Preset lines: presetN=frequency,name  (empty = presetN=)\n")
        append("version=1\n")
        append("last_frequency=${formatMhz(lastFrequency)}\n")
        append("ta=${if (taEnabled) 1 else 0}\n")
        append("background=#%06X\n".format(background))
        append("mono=${if (forceMono) 1 else 0}\n")
        append("fullscreen=${if (fullScreen) 1 else 0}\n")
        append("levelling=${if (levelling) 1 else 0}\n")
        append("detailedlog=${if (detailedLog) 1 else 0}\n")
        for (i in 0 until COUNT) {
            val f = this@Presets.get(i)
            append("preset${i + 1}=")
            if (f > 0) append(formatMhz(f)).append(',').append(this@Presets.name(i))
            append('\n')
        }
        append("# DAB preset lines: dab_presetN=channel|frequency Hz|service id (hex)|name|ensemble\n")
        for (i in 0 until COUNT) append("dab_preset${i + 1}=${dab(i)?.encode() ?: ""}\n")
    }

    /** Applies a CarPi-Radio.cfg (or an old radio.cfg). Returns the number of settings read. */
    fun importText(text: String): Int {
        var n = 0
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq < 0) continue
            val key = line.substring(0, eq).trim().lowercase()
            val value = line.substring(eq + 1).trim()
            try {
                when {
                    key == "last_frequency" -> { lastFrequency = mhzToHz(value); n++ }
                    key == "ta" -> { taEnabled = value == "1"; n++ }
                    key == "background" -> { background = value.removePrefix("#").toInt(16); n++ }
                    key == "mono" -> { forceMono = value == "1"; n++ }
                    key == "fullscreen" -> { fullScreen = value == "1"; n++ }
                    key == "levelling" -> { levelling = value == "1"; n++ }
                    key == "detailedlog" -> { detailedLog = value == "1"; n++ }
                    key.startsWith("dab_preset") -> {
                        val i = key.removePrefix("dab_preset").toInt() - 1
                        if (i in 0 until COUNT) {
                            setDab(i, if (value.isEmpty()) null
                                else io.github.carrisma1978.carpiradio.dab.DabStation.decode(value) ?: continue)
                            n++
                        }
                    }
                    key.startsWith("preset") -> {
                        val i = key.removePrefix("preset").toInt() - 1
                        if (i in 0 until COUNT) {
                            if (value.isEmpty()) { set(i, 0); setName(i, "") }
                            else {
                                val parts = value.split(",", limit = 2)
                                set(i, mhzToHz(parts[0]))
                                setName(i, if (parts.size > 1) parts[1].trim() else "")
                            }
                            n++
                        }
                    }
                }
            } catch (_: Exception) { /* skip bad line */ }
        }
        return n
    }

    private fun mhzToHz(s: String): Int {
        val hz = Math.round(s.trim().toDouble() * 10).toInt() * STEP
        require(hz in FM_MIN..FM_MAX)
        return hz
    }
}

fun clampFm(hz: Int): Int = when {
    hz > Presets.FM_MAX -> Presets.FM_MIN
    hz < Presets.FM_MIN -> Presets.FM_MAX
    else -> hz
}

fun formatMhz(hz: Int): String = String.format(java.util.Locale.UK, "%.1f", hz / 1e6)
