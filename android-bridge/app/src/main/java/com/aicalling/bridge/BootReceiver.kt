package com.aicalling.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * BootReceiver
 * Automatically restores the 24/7 BridgeForegroundService and schedules the
 * 15-minute WorkManager watchdog after device reboot or app update.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val prefs = context.getSharedPreferences(BridgeForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
            val autoStart = prefs.getBoolean(BridgeForegroundService.KEY_AUTO_START, true)
            val hasUrl = !prefs.getString(BridgeForegroundService.KEY_SERVER_URL, "").isNullOrBlank()
            if (autoStart && hasUrl) {
                Log.i(TAG, "Auto-starting BridgeForegroundService after $action")
                BridgeForegroundService.start(context)
                BridgeWatchdogWorker.schedule(context)
            }
        }
    }
}
