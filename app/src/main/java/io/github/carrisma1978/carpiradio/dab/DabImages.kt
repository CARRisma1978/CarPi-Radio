package io.github.carrisma1978.carpiradio.dab

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import io.github.carrisma1978.carpiradio.RadioEngine
import java.io.File

/**
 * DAB pictures (step 6): the slideshow (MOT) of the station playing and station logos
 * (SPI), saved by the decoder as <logoDir>/<sid hex>.img so they show at once next time.
 * Polled by the radio thread every 0.5 s while DAB plays.
 */
object DabImages {
    @Volatile var logoDir: File? = null
        private set
    @Volatile var slide: Bitmap? = null
        private set
    @Volatile var logo: Bitmap? = null
        private set
    /** Changes whenever slide or logo changes (UI and notification redraw). */
    @Volatile var version = 0
        private set
    private var slideVer = -1
    private var logoVer = -1
    private var logoSid = -1
    private val cache = HashMap<Int, Bitmap?>()

    fun init(dir: File) {
        if (logoDir != null) return
        dir.mkdirs()
        logoDir = dir
        if (DabNative.loaded) DabNative.setLogoDir(dir.absolutePath)
    }

    fun poll(sid: Int) {
        val sv = DabNative.slideVersion()
        if (sv != slideVer) {
            slideVer = sv
            val b = DabNative.slide()
            slide = b?.let { decode(it) }
            if (b != null) Log.i(RadioEngine.TAG, "dab slide shown: ${slide?.width}x${slide?.height}" +
                if (slide == null) " (could not decode ${b.size} bytes)" else "")
            version++
        }
        val lv = DabNative.pollExtras()
        if (lv != logoVer || sid != logoSid) {
            if (lv != logoVer) synchronized(cache) { cache.clear() }
            logoVer = lv; logoSid = sid
            logo = logoFor(sid)
            version++
        }
    }

    /** Saved logo of service [sid], or null. */
    fun logoFor(sid: Int): Bitmap? = synchronized(cache) {
        cache.getOrPut(sid) {
            logoDir?.let { File(it, "${Integer.toHexString(sid)}.img") }?.takeIf { it.isFile }
                ?.let { BitmapFactory.decodeFile(it.path) }
        }
    }

    /** What to show for the station playing: the slide, else the logo. */
    fun current(): Bitmap? = slide ?: logo

    /** Back to FM. */
    fun clear() {
        slide = null; logo = null; logoSid = -1; slideVer = -1
        version++
    }

    private fun decode(b: ByteArray): Bitmap? = try {
        BitmapFactory.decodeByteArray(b, 0, b.size)
    } catch (e: Exception) { null }
}
