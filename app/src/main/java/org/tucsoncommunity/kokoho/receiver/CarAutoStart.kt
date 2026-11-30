package org.tucsoncommunity.kokoho.receiver

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.KokohoApp
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.util.Permissions
import org.tucsoncommunity.kokoho.util.Prefs

/**
 * Starts scanning when the phone connects to your car (its Bluetooth, chosen in Settings, or Android Auto)
 * and stops it when you leave - but only if it was started this way, so a scan you started yourself is never cut off.
 */
object CarAutoStart {

    private const val TAG = "CarAutoStart"

    fun onCarConnected(context: Context, why: String) {
        val scan = Prefs.carAutoStart(context)
        if (!scan) return
        if (Permissions.missingRequired(context).isNotEmpty()) return
        try {
            if (!ScanForegroundService.isRunning) {
                ScanForegroundService.start(context)
                Prefs.setStartedByCar(context, true)
                Log.i(TAG, "Scanning started: $why")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not start scanning ($why)", e)
            return
        }
    }

    fun onCarDisconnected(context: Context, why: String) {
        if (Prefs.recordingByCar(context)) {
            Prefs.setRecordingByCar(context, false)
        }
        if (!Prefs.startedByCar(context)) return
        Prefs.setStartedByCar(context, false)
        if (ScanForegroundService.isRunning) {
            ScanForegroundService.stop(context)
            Log.i(TAG, "Scanning stopped: $why")
        }
    }

    /** The running scan switches its GPS rate for the trace starting or ending. */
    private fun refreshLocation(context: Context) {
        if (ScanForegroundService.isRunning) runCatching {
            context.startService(Intent(context, ScanForegroundService::class.java).setAction(ScanForegroundService.ACTION_REFRESH_LOCATION))
        }
    }
}

/** Bluetooth connect / disconnect of one of the chosen car devices. */
class CarBluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val address = device?.address ?: return
        if (address !in Prefs.carDevices(context)) return
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                CarAutoStart.onCarConnected(context, "car Bluetooth connected")
                if (Prefs.carMusic(context)) Prefs.carMusicApp(context)?.let { CarMusic.play(context, it, goAsync()) }
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> CarAutoStart.onCarDisconnected(context, "car Bluetooth disconnected")
        }
    }
}
