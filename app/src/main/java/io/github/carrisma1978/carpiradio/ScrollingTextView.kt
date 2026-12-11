package io.github.carrisma1978.carpiradio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View

/**
 * One line of text that scrolls smoothly when it is too long (build 55). Replaces
 * TextView's marquee, which restarted whenever the screen around it was laid out again
 * (every second), so it only crept a few pixels and never showed the end of the line.
 * Cycle: show the start for 2 s, scroll at 60 dp/s until the end is visible, hold the
 * end for 2 s, back to the start. Layout passes do not disturb it; new text restarts it.
 */
class ScrollingTextView(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var text = ""
    private var textW = 0f
    private var cycleStart = SystemClock.uptimeMillis()

    /** Centred when it fits (FM / no logo), else left-aligned. */
    var centred = true
        set(v) { if (field != v) { field = v; invalidate() } }

    var color: Int
        get() = paint.color
        set(v) { paint.color = v; invalidate() }

    fun setText(t: String) {
        if (t == text) return
        text = t
        textW = paint.measureText(text)
        cycleStart = SystemClock.uptimeMillis()
        invalidate()
    }

    fun setTextSizePx(px: Float) {
        if (Math.abs(paint.textSize - px) < 0.5f) return
        paint.textSize = px
        textW = paint.measureText(text)
        requestLayout(); invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fm = paint.fontMetrics
        val h = Math.ceil((fm.descent - fm.ascent).toDouble()).toInt() + paddingTop + paddingBottom
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), h)
    }

    override fun onDraw(c: Canvas) {
        val y = paddingTop - paint.fontMetrics.ascent
        val room = width.toFloat()
        if (textW <= room) {
            c.drawText(text, if (centred) (room - textW) / 2 else 0f, y, paint)
            return
        }
        val travel = textW - room + 4 * d
        val scrollMs = (travel / (60 * d) * 1000).toLong()
        val hold = 2000L
        val t = (SystemClock.uptimeMillis() - cycleStart) % (hold + scrollMs + hold)
        val offset = when {
            t < hold -> 0f
            t < hold + scrollMs -> travel * (t - hold) / scrollMs
            else -> travel
        }
        c.save()
        c.clipRect(0f, 0f, room, height.toFloat())
        c.drawText(text, -offset, y, paint)
        c.restore()
        postInvalidateOnAnimation()
    }
}
