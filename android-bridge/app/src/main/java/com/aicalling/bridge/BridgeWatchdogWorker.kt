package com.aicalling.bridge

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * BridgeWatchdogWorker
 * 15-minute periodic WorkManager health check that revives BridgeForegroundService
 * if the Android OS or OEM battery killer ever terminates the process.
 */
class BridgeWatchdogWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "BridgeWatchdogWorker"
        private const val UNIQUE_WORK_NAME = "ai_calling_bridge_watchdog"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<BridgeWatchdogWorker>(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            Log.i(TAG, "Scheduled 15-minute BridgeWatchdogWorker.")
        }
    }

    override suspend fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences(
            BridgeForegroundService.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val autoStart = prefs.getBoolean(BridgeForegroundService.KEY_AUTO_START, false)
        val hasConfig = !prefs.getString(BridgeForegroundService.KEY_SERVER_URL, "").isNullOrBlank() &&
            !prefs.getString(BridgeForegroundService.KEY_AUTH_TOKEN, "").isNullOrBlank()

        if (autoStart && hasConfig) {
            val alive = BridgeForegroundService.isRunning &&
                (BridgeForegroundService.instance?.isWebSocketConnected() == true)
            if (!alive) {
                Log.w(TAG, "Watchdog detected offline bridge -> restarting BridgeForegroundService.")
                BridgeForegroundService.start(applicationContext)
            }
        }
        return Result.success()
    }
}
