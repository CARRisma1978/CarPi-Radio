package io.github.carrisma1978.carpiradio.sdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import org.xmlpull.v1.XmlPullParser
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import io.github.carrisma1978.carpiradio.R
import io.github.carrisma1978.carpiradio.RadioEngine

/**
 * Finds the RTL-SDR dongle on USB and gets Android's permission to use it
 * (build 48, built-in driver). Known dongles: res/xml/rtl_sdr_device_filter.xml,
 * the list the "Rtl-sdr driver" app uses.
 */
object UsbSdr {
    private const val ACTION_PERMISSION = "io.github.carrisma1978.carpiradio.USB_PERMISSION"
    private var known: Set<Int>? = null

    private fun knownIds(ctx: Context): Set<Int> {
        known?.let { return it }
        val ids = HashSet<Int>()
        val p = ctx.resources.getXml(R.xml.rtl_sdr_device_filter)
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType == XmlPullParser.START_TAG && p.name == "usb-device") {
                val v = p.getAttributeValue(null, "vendor-id")?.let { Integer.decode(it) } ?: continue
                val d = p.getAttributeValue(null, "product-id")?.let { Integer.decode(it) } ?: continue
                ids.add((v shl 16) or d)
            }
        }
        p.close()
        known = ids
        return ids
    }

    private fun manager(ctx: Context) = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    /** The first known RTL-SDR dongle plugged in, or null. */
    fun find(ctx: Context): UsbDevice? {
        val ids = knownIds(ctx)
        return manager(ctx).deviceList.values.firstOrNull { ((it.vendorId shl 16) or it.productId) in ids }
    }

    fun hasPermission(ctx: Context, d: UsbDevice) = manager(ctx).hasPermission(d)

    /** Shows Android's "Allow CarPi Radio to access …?" dialog; [done] runs on the main thread. */
    fun requestPermission(ctx: Context, d: UsbDevice, done: (Boolean) -> Unit) {
        val app = ctx.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                app.unregisterReceiver(this)
                val ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                Log.i(RadioEngine.TAG, "built-in driver: USB permission ${if (ok) "granted" else "refused"}")
                done(ok)
            }
        }
        val filter = IntentFilter(ACTION_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), flags)
        manager(ctx).requestPermission(d, pi)
    }

    /** Opens the dongle for the native driver: (connection, device), or null if not possible. */
    fun open(ctx: Context): Pair<UsbDeviceConnection, UsbDevice>? {
        val d = find(ctx) ?: return null
        if (!hasPermission(ctx, d)) return null
        val c = manager(ctx).openDevice(d) ?: return null
        return c to d
    }
}
