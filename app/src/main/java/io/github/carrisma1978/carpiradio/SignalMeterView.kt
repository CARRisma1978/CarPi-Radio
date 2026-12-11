package io.github.carrisma1978.carpiradio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Vertical signal meter (build 54): 10 segments filling from the bottom, lit green,
 * with the mark (0-10) underneath. mark = -1 shows all segments unlit and no number.
 */
class SignalMeterView(context: Context) : View(context) {
    var mark = -1
        set(v) { if (field != v) { field = v; invalidate() } }

    private val d = context.resources.displayMetrics.density
    private val lit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(120, 200, 140) }
    private val unlit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(58, 64, 72) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(120, 200, 140); textAlign = Paint.Align.CENTER; textSize = 16 * d
    }
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val numberH = 24 * d
        val gap = 4 * d
        val segH = (height - numberH - 9 * gap) / 10f
        val w = width.toFloat()
        val inset = w * 0.07f
        for (i in 0 until 10) {           // i = 0 is the bottom segment
            val bottom = height - numberH - i * (segH + gap)
            r.set(inset, bottom - segH, w - inset, bottom)
            c.drawRoundRect(r, 3 * d, 3 * d, if (i < mark) lit else unlit)
        }
        if (mark >= 0) c.drawText(mark.toString(), w / 2, height - 5 * d, text)
    }
}
