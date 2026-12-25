package com.aicalling.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * BridgeForegroundService
 * - Bulletproof 24/7 anti-kill Foreground Service with WakeLock & WifiLock
 * - Streams real-time Live Transcript lines (<200ms) to LiveCallActivity
 * - Triggers Hard Full-Screen Takeover Alert (heavy vibration + ringtone + full-screen intent)
 *   on `TAKEOVER_REQUEST` and orchestrates `TAKEOVER_ACTIVE`, `TAKEOVER_ENDED`, `TAKEOVER_SKIPPED`.
 */
class BridgeForegroundService : Service() {

    data class TranscriptEntry(
        val speaker: String,
        val text: String,
        val timestampMs: Long
    )

    enum class TakeoverState {
        IDLE,
        ALERTING,
        OWNER_ACTIVE
    }

    interface LiveUiListener {
        fun onTranscriptUpdated(entries: List<TranscriptEntry>)
        fun onCallMetaUpdated(leadName: String, phoneNumber: String, state: TakeoverState, reason: String)
    }

    companion object {
        private const val TAG = "BridgeForegroundSvc"
        const val PREFS_NAME = "ai_calling_bridge_prefs"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_AUTH_TOKEN = "auth_token"
        const val KEY_AUTO_START = "auto_start_enabled"

        const val ACTION_START = "com.aicalling.bridge.ACTION_START"
        const val ACTION_STOP = "com.aicalling.bridge.ACTION_STOP"
        const val ACTION_RECONNECT = "com.aicalling.bridge.ACTION_RECONNECT"
        const val ACTION_ACCEPT_TAKEOVER = "com.aicalling.bridge.ACTION_ACCEPT_TAKEOVER"
        const val ACTION_SKIP_TAKEOVER = "com.aicalling.bridge.ACTION_SKIP_TAKEOVER"

        private const val CHANNEL_ID = "ai_calling_bridge_channel"
        private const val TAKEOVER_CHANNEL_ID = "ai_calling_takeover_urgent"
        private const val NOTIFICATION_ID = 4201
        private const val TAKEOVER_NOTIFICATION_ID = 4202

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var connectionStatus: String = "Bridge stopped"
            private set
        @Volatile var instance: BridgeForegroundService? = null
            private set

        val liveTranscript = CopyOnWriteArrayList<TranscriptEntry>()

        @Volatile var activeLeadName: String = "No active call"
        @Volatile var activePhoneNumber: String = ""
        @Volatile var takeoverState: TakeoverState = TakeoverState.IDLE
        @Volatile var takeoverReason: String = ""
        @Volatile var listenLiveEnabled: Boolean = false

        @Volatile var uiListener: LiveUiListener? = null

        fun start(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wsClient: WebSocketClient? = null
    private var audioBridge: AudioStreamBridge? = null
    private var activeRingtone: Ringtone? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_AUTO_START, false).apply()
                teardown()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_ACCEPT_TAKEOVER -> {
                acceptOwnerTakeover()
                return START_STICKY
            }

            ACTION_SKIP_TAKEOVER -> {
                skipOwnerTakeover()
                return START_STICKY
            }

            ACTION_RECONNECT, ACTION_START, null -> {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_AUTO_START, true).apply()
                promoteToForeground("AI Calling Bridge Active — Connecting...")
                acquireLocks()
                connectFromPrefs()
                BridgeWatchdogWorker.schedule(applicationContext)
                isRunning = true
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        teardown()
        instance = null
        super.onDestroy()
    }

    fun sendControl(json: JSONObject): Boolean = wsClient?.sendControl(json) ?: false

    fun isWebSocketConnected(): Boolean = wsClient?.isConnected() ?: false

    fun startAudioStream() {
        liveTranscript.clear()
        takeoverState = TakeoverState.IDLE
        takeoverReason = ""
        if (audioBridge == null) {
            audioBridge = AudioStreamBridge(applicationContext) { pcmFrame ->
                wsClient?.sendPcmAudio(pcmFrame)
            }
        }
        audioBridge?.start()
        audioBridge?.setListenLive(listenLiveEnabled)
        notifyUiMeta()
    }

    fun stopAudioStream() {
        stopTakeoverAlarm()
        takeoverState = TakeoverState.IDLE
        takeoverReason = ""
        audioBridge?.stop()
        notifyUiMeta()
    }

    fun setListenLive(enabled: Boolean) {
        listenLiveEnabled = enabled
        audioBridge?.setListenLive(enabled)
    }

    fun acceptOwnerTakeover() {
        stopTakeoverAlarm()
        takeoverState = TakeoverState.OWNER_ACTIVE
        audioBridge?.setOwnerTakeover(true)
        sendControl(JSONObject().put("type", "TAKEOVER_ACTIVE"))
        notifyUiMeta()
        openLiveCallScreen(isTakeoverAlert = false)
    }

    fun endOwnerTakeover() {
        stopTakeoverAlarm()
        takeoverState = TakeoverState.IDLE
        audioBridge?.setOwnerTakeover(false)
        sendControl(JSONObject().put("type", "TAKEOVER_ENDED"))
        notifyUiMeta()
    }

    fun skipOwnerTakeover() {
        stopTakeoverAlarm()
        takeoverState = TakeoverState.IDLE
        audioBridge?.setOwnerTakeover(false)
        sendControl(JSONObject().put("type", "TAKEOVER_SKIPPED"))
        notifyUiMeta()
    }

    private fun connectFromPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val serverUrl = prefs.getString(KEY_SERVER_URL, "")?.trim().orEmpty()
        val token = prefs.getString(KEY_AUTH_TOKEN, "")?.trim().orEmpty()

        wsClient?.disconnect()
        if (serverUrl.isEmpty() || token.isEmpty()) {
            updateStatus("Configure Server URL & Auth Token")
            return
        }

        audioBridge = AudioStreamBridge(applicationContext) { pcmFrame ->
            wsClient?.sendPcmAudio(pcmFrame)
        }

        wsClient = WebSocketClient(
            serverBaseUrl = serverUrl,
            authToken = token,
            onControlMessage = { json -> handleIncomingControl(json) },
            onDownlinkAudio = { pcm -> audioBridge?.playDownlinkAudio(pcm) },
            onConnectionStateChanged = { connected, detail ->
                val msg = if (connected) "Online ($detail)" else "Offline ($detail)"
                updateStatus(msg)
            }
        ).also { it.connect() }
    }

    private fun handleIncomingControl(msg: JSONObject) {
        when (msg.optString("type").lowercase()) {
            "transcript" -> {
                val speaker = msg.optString("speaker", "AI").uppercase()
                val text = msg.optString("text", "").trim()
                if (text.isNotEmpty()) {
                    liveTranscript.add(
                        TranscriptEntry(
                            speaker = speaker,
                            text = text,
                            timestampMs = msg.optLong("ts", System.currentTimeMillis())
                        )
                    )
                    uiListener?.onTranscriptUpdated(liveTranscript.toList())
                }
            }

            "session_ready" -> {
                activeLeadName = msg.optString("lead_name", "Active Lead")
                activePhoneNumber = msg.optString("phone_number", "")
                takeoverState = TakeoverState.IDLE
                notifyUiMeta()
            }

            "takeover_request" -> {
                activeLeadName = msg.optString("lead_name", activeLeadName)
                activePhoneNumber = msg.optString("phone_number", activePhoneNumber)
                takeoverReason = msg.optString("reason", "Lead wants to speak with owner/developer")
                takeoverState = TakeoverState.ALERTING
                triggerHardTakeoverAlert(activeLeadName, takeoverReason)
                notifyUiMeta()
            }

            else -> {
                CallAccessibilityService.instance?.handleCloudCommand(msg)
                    ?: handleFallbackCommand(msg)
            }
        }
    }

    private fun triggerHardTakeoverAlert(leadName: String, reason: String) {
        // 1. Heavy vibration + custom ringtone
        try {
            val pattern = longArrayOf(0, 500, 200, 500, 200, 700)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                vib?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Vibration failed: ${e.message}")
        }

        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            activeRingtone?.stop()
            activeRingtone = RingtoneManager.getRingtone(applicationContext, uri)?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    isLooping = true
                }
                play()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ringtone alert failed: ${e.message}")
        }

        // 2. High-priority Full-Screen Intent Notification with TAKE OVER / SKIP buttons
        val fullScreenIntent = Intent(this, LiveCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(LiveCallActivity.EXTRA_TAKEOVER_ALERT, true)
        }
        val fullScreenPending = PendingIntent.getActivity(
            this,
            10,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val acceptPending = PendingIntent.getService(
            this,
            11,
            Intent(this, BridgeForegroundService::class.java).apply { action = ACTION_ACCEPT_TAKEOVER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val skipPending = PendingIntent.getService(
            this,
            12,
            Intent(this, BridgeForegroundService::class.java).apply { action = ACTION_SKIP_TAKEOVER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alertNotif = NotificationCompat.Builder(this, TAKEOVER_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("OWNER TAKEOVER REQUEST: $leadName")
            .setContentText(reason)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullScreenPending, true)
            .addAction(android.R.drawable.ic_menu_call, "TAKE OVER CALL", acceptPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "SKIP / BUSY", skipPending)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.notify(TAKEOVER_NOTIFICATION_ID, alertNotif)

        // 3. Also bring LiveCallActivity directly to foreground
        openLiveCallScreen(isTakeoverAlert = true)
    }

    private fun stopTakeoverAlarm() {
        try { activeRingtone?.stop() } catch (_: Exception) {}
        activeRingtone = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator?.cancel()
            } else {
                @Suppress("DEPRECATION")
                (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.cancel()
            }
        } catch (_: Exception) {}
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(TAKEOVER_NOTIFICATION_ID)
    }

    private fun openLiveCallScreen(isTakeoverAlert: Boolean) {
        try {
            val intent = Intent(this, LiveCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(LiveCallActivity.EXTRA_TAKEOVER_ALERT, isTakeoverAlert)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to launch LiveCallActivity directly: ${e.message}")
        }
    }

    private fun notifyUiMeta() {
        uiListener?.onCallMetaUpdated(activeLeadName, activePhoneNumber, takeoverState, takeoverReason)
    }

    private fun handleFallbackCommand(msg: JSONObject) {
        if (msg.optString("type").equals("SAVE_CONTACT", ignoreCase = true)) {
            ContactManager.saveLeadContact(
                applicationContext,
                msg.optString("display_name", "Lead"),
                msg.optString("phone_number", ""),
                msg.optString("notes", "")
            )
        }
    }

    private fun promoteToForeground(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIFICATION_ID, notification, fgsTypes)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateStatus(statusText: String) {
        connectionStatus = statusText
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification("AI Calling Bridge Active — $statusText"))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, LiveCallActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BridgeForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("AI Calling Bridge Active")
            .setContentText(contentText)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    private fun ensureNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val persistenceChannel = NotificationChannel(
            CHANNEL_ID,
            "AI Calling Bridge Persistence",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the AI Calling WebSocket & Audio DSP Bridge alive 24/7."
        }
        nm.createNotificationChannel(persistenceChannel)

        val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val takeoverChannel = NotificationChannel(
            TAKEOVER_CHANNEL_ID,
            "Urgent Owner Call Takeover Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Full-screen high-priority alert when a lead requests to speak with the owner."
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 500, 200, 500, 200, 700)
            setSound(
                ringtoneUri,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(takeoverChannel)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AICallingBridge::WebSocketWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire()
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock failed: ${e.message}")
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "AICallingBridge::WifiLock")
                wifiLock?.setReferenceCounted(false)
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock failed: ${e.message}")
        }
    }

    private fun teardown() {
        stopTakeoverAlarm()
        isRunning = false
        connectionStatus = "Bridge stopped"
        audioBridge?.stop()
        audioBridge = null
        wsClient?.disconnect()
        wsClient = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }
}
