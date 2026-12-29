package com.example.n160

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Arms pocket auto-connect in BajajBleService after device reboot or app update
 * when a previously paired Pulsar cluster MAC is stored.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.getSharedPreferences("n160_ble", Context.MODE_PRIVATE)
        val mac = prefs.getString("last_connected_mac", null)
        if (mac.isNullOrBlank()) return
        try {
            val svcIntent = Intent(context, BajajBleService::class.java).apply {
                this.action = BajajBleService.ACTION_START
            }
            ContextCompat.startForegroundService(context, svcIntent)
        } catch (e: Exception) {
            Log.w("BootReceiver", "Could not start BajajBleService on $action: ${e.message}")
        }
    }
}
