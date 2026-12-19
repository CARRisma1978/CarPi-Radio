package io.github.carrisma1978.carpiradio

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.util.Log

/**
 * Receives "SDR dongle attached" from Android, with nothing on screen. It keeps the "Always"
 * USB permission for CarPi Radio, but no longer opens the radio when the dongle reconnects
 * by itself: only when CarPi Radio is already open is the attach passed on (it restarts the
 * radio if the dongle had dropped out). Otherwise CarPi Radio stays closed.
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (MainActivity.alive && !RadioEngine.isRunning) {
            Log.i(RadioEngine.TAG, "SDR dongle attached: CarPi Radio is open, passing it on")
            startActivity(Intent(this, MainActivity::class.java)
                .setAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            Log.i(RadioEngine.TAG, "SDR dongle attached: " +
                if (MainActivity.alive) "radio already running" else "CarPi Radio not open, left closed")
        }
        finish()
    }
}
