package io.github.carrisma1978.carpiradio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/**
 * Horizontal band graph 87.5 - 108 MHz: one bar per 100 kHz channel, height = signal above the
 * noise floor. Colours: blue = measured, yellow = being checked, green = stereo station,
 * white = mono station, dark = rejected. Tap a bar to tune there.
 */
class ScanGraphView(context: Context) : View(context) {

    var picture: Scanner.Picture = Scanner.Picture()
        set(v) { field = v; postInvalidate() }
    var tunedHz: Int = 0
        set(v) { field = v; postInvalidate() }
    var onTap: ((Int) -> Unit)? = null

    private val dens = resources.displayMetrics.density
    private val bar = Paint()
    private val axis = Paint().apply { color = Color.rgb(90, 96, 106); strokeWidth = dens }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(170, 176, 186); textSize = 12 * dens; textAlign = Paint.Align.CENTER }
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12 * dens }
    private val marker = Paint().apply { color = Color.rgb(255, 80, 60); strokeWidth = 2 * dens }
    private val tuned = Paint().apply { color = Color.rgb(255, 196, 0); strokeWidth = 2 * dens }

    private val maxDb = 40f
    private val left get() = 8 * dens
    private val right get() = width - 8 * dens
    private val bottom get() = height - 20 * dens
    private val top get() = 70 * dens     // room for station names above the bars

    private fun xOf(ch: Int) = left + (right - left) * (ch + 0.5f) / Scanner.CHANNELS

    override fun onDraw(c: Canvas) {
        val p = picture
        val w = (right - left) / Scanner.CHANNELS
        c.drawLine(left, bottom, right, bottom, axis)
        for (mhz in 88..108 step 2) {
            val x = xOf(Scanner.channelOf(mhz * 1_000_000))
            c.drawLine(x, bottom, x, bottom + 4 * dens, axis)
            c.drawText("$mhz", x, bottom + 16 * dens, label)
        }
        for (ch in 0 until Scanner.CHANNELS) {
            val lv = p.level[ch]
            if (lv.isNaN()) continue
            val h = (lv.coerceIn(0f, maxDb) / maxDb) * (bottom - top)
            bar.color = when (p.kind[ch]) {
                1 -> Color.rgb(255, 196, 0)
                2 -> Color.rgb(230, 230, 230)
                3 -> Color.rgb(60, 200, 90)
                4 -> Color.rgb(60, 64, 72)
                else -> Color.rgb(60, 110, 170)
            }
            val x = xOf(ch)
            c.drawRect(x - w * 0.4f, bottom - maxOf(h, dens), x + w * 0.4f, bottom, bar)
            val nm = p.name[ch]
            if (nm != null) {
                c.save()
                c.rotate(-90f, x + 4 * dens, bottom - h - 4 * dens)
                c.drawText(nm, x + 4 * dens, bottom - h - 4 * dens, name)
                c.restore()
            }
        }
        if (tunedHz > 0) {
            val x = xOf(Scanner.channelOf(tunedHz))
            c.drawLine(x, bottom, x, bottom + 6 * dens, tuned)
        }
        val cur = p.current
        if (cur >= 0) {
            val x = xOf(cur)
            c.drawLine(x, top - 10 * dens, x, bottom, marker)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP && onTap != null) {
            var ch = ((e.x - left) / (right - left) * Scanner.CHANNELS).toInt().coerceIn(0, Scanner.CHANNELS - 1)
            // snap to the nearest found station within 3 channels
            val p = picture
            var best = -1
            for (d in 0..3) {
                for (j in intArrayOf(ch - d, ch + d)) {
                    if (j in 0 until Scanner.CHANNELS && (p.kind[j] == 2 || p.kind[j] == 3)) { best = j; break }
                }
                if (best >= 0) break
            }
            if (best >= 0) ch = best
            onTap?.invoke(Scanner.channelFreq(ch))
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
