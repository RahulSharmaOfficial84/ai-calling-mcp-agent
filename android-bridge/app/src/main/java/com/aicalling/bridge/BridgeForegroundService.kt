package com.aicalling.bridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * BridgeForegroundService
 * - Bulletproof 24/7 anti-kill Foreground Service with WakeLock & WifiLock
 * - Registers dynamic ACTION_PHONE_STATE_CHANGED BroadcastReceiver to capture
 *   EXTRA_INCOMING_NUMBER on Android 10-14+, query /api/check-call, auto-answer
 *   via TelecomManager.acceptRingingCall(), and start/stop AI voice on OFFHOOK/IDLE
 * - Directly places SIM outbound calls via TelecomManager.placeCall / ACTION_CALL
 * - Streams real-time Live Transcript lines (<200ms) to LiveCallActivity
 * - Triggers Hard Full-Screen Takeover Alert on `TAKEOVER_REQUEST`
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wsClient: WebSocketClient? = null
    private var audioBridge: AudioStreamBridge? = null
    private var activeRingtone: Ringtone? = null
    private var callKickoffJob: Job? = null

    @Volatile private var activeVoiceSession: Boolean = false
    @Volatile private var pendingInboundPhone: String = ""
    @Volatile private var pendingInboundName: String = ""
    @Volatile private var pendingInboundApproved: Boolean = false
    @Volatile private var lastCheckedRingNumber: String = ""
    @Volatile private var lastCheckedRingTs: Long = 0L

    private var phoneStateReceiverRegistered = false

    private val phoneStateReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
            val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.trim().orEmpty()

            when (stateStr) {
                TelephonyManager.EXTRA_STATE_RINGING -> {
                    if (incomingNumber.isEmpty()) return
                    val now = System.currentTimeMillis()
                    if (incomingNumber == lastCheckedRingNumber && (now - lastCheckedRingTs) < 4000L) return
                    lastCheckedRingNumber = incomingNumber
                    lastCheckedRingTs = now

                    Log.i(TAG, "Incoming SIM call detected via PHONE_STATE: $incomingNumber")
                    val savedName = ContactManager.lookupContactName(applicationContext, incomingNumber)
                    val isSaved = savedName != null
                    scope.launch {
                        val action = queryCloudCheckCall(
                            phone = incomingNumber,
                            isSaved = isSaved,
                            direction = "INBOUND",
                            callerName = savedName.orEmpty()
                        )
                        sendClientLog("INBOUND_CHECK:$incomingNumber:$action")
                        if (action == "AUTO_HANDLE") {
                            pendingInboundPhone = incomingNumber
                            pendingInboundName = savedName ?: "Caller"
                            pendingInboundApproved = true
                            activeLeadName = pendingInboundName
                            activePhoneNumber = incomingNumber
                            notifyUiMeta()
                            acceptSimCallDirect()
                        }
                    }
                }

                TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                    if (pendingInboundApproved && pendingInboundPhone.isNotBlank() && !activeVoiceSession) {
                        val phone = pendingInboundPhone
                        val name = pendingInboundName
                        pendingInboundApproved = false
                        scope.launch {
                            delay(600L)
                            val isSaved = ContactManager.isNumberSaved(applicationContext, phone)
                            sendControl(
                                JSONObject().apply {
                                    put("type", "CALL_STARTED")
                                    put("phone_number", phone)
                                    put("lead_name", name)
                                    put("direction", "INBOUND")
                                    put("channel", "SIM")
                                    put("is_saved_in_contacts", isSaved)
                                }
                            )
                            startAudioStream()
                            enforceSpeakerphone()
                        }
                    }
                }

                TelephonyManager.EXTRA_STATE_IDLE -> {
                    pendingInboundApproved = false
                    pendingInboundPhone = ""
                    pendingInboundName = ""
                    if (activeVoiceSession) {
                        stopAudioStream()
                        sendControl(JSONObject().put("type", "CALL_ENDED"))
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureNotificationChannels()
        registerPhoneStateReceiver()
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
                registerPhoneStateReceiver()
                connectFromPrefs()
                BridgeWatchdogWorker.schedule(applicationContext)
                isRunning = true
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterPhoneStateReceiver()
        teardown()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    private fun registerPhoneStateReceiver() {
        if (phoneStateReceiverRegistered) return
        try {
            val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            ContextCompat.registerReceiver(
                this,
                phoneStateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            phoneStateReceiverRegistered = true
            Log.i(TAG, "Registered dynamic PHONE_STATE receiver for incoming calls.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed registering PHONE_STATE receiver: ${e.message}")
        }
    }

    private fun unregisterPhoneStateReceiver() {
        if (!phoneStateReceiverRegistered) return
        try {
            unregisterReceiver(phoneStateReceiver)
        } catch (_: Exception) {}
        phoneStateReceiverRegistered = false
    }

    fun sendControl(json: JSONObject): Boolean = wsClient?.sendControl(json) ?: false

    fun isWebSocketConnected(): Boolean = wsClient?.isConnected() ?: false

    fun startAudioStream() {
        if (activeVoiceSession) return
        activeVoiceSession = true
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
        callKickoffJob?.cancel()
        activeVoiceSession = false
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

            "dial_outbound", "dial_reminder" -> {
                val channel = msg.optString("channel", "SIM").uppercase()
                if (channel == "SIM") {
                    handleDirectSimOutbound(msg)
                } else {
                    CallAccessibilityService.instance?.handleCloudCommand(msg)
                        ?: sendClientLog("WHATSAPP_ACCESSIBILITY_UNBOUND")
                }
            }

            "hangup_call" -> {
                hangUpSimDirect()
                CallAccessibilityService.instance?.handleCloudCommand(msg)
                stopAudioStream()
            }

            "save_contact" -> {
                ContactManager.saveLeadContact(
                    applicationContext,
                    msg.optString("display_name", "Lead"),
                    msg.optString("phone_number", ""),
                    msg.optString("notes", "")
                )
            }

            else -> {
                CallAccessibilityService.instance?.handleCloudCommand(msg)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun acceptSimCallDirect() {
        mainHandler.post {
            val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return@post
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    @Suppress("DEPRECATION")
                    tm.acceptRingingCall()
                    sendClientLog("INBOUND_ACCEPTED_OK")
                } catch (e: Exception) {
                    Log.e(TAG, "acceptRingingCall failed: ${e.message}")
                    sendClientLog("INBOUND_ACCEPT_FAILED:${e.message}")
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleDirectSimOutbound(msg: JSONObject) {
        val phone = msg.optString("phone_number", "").trim()
        val leadName = msg.optString("lead_name", "Lead").trim()
        val direction = if (msg.optString("type").equals("DIAL_REMINDER", ignoreCase = true)) {
            "REMINDER"
        } else {
            "OUTBOUND"
        }
        val prompt = msg.optString("message_prompt", "")

        if (phone.isEmpty()) {
            sendClientLog("DIAL_ERROR:EMPTY_PHONE")
            return
        }

        activeLeadName = leadName
        activePhoneNumber = phone
        notifyUiMeta()

        mainHandler.post {
            var placed = false
            try {
                val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (tm != null) {
                    val uri = Uri.fromParts("tel", phone, null)
                    val extras = Bundle().apply {
                        putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
                    }
                    tm.placeCall(uri, extras)
                    placed = true
                    sendClientLog("TELECOM_PLACE_CALL_OK:$phone")
                }
            } catch (e: Exception) {
                Log.w(TAG, "TelecomManager.placeCall failed (${e.message}), trying ACTION_CALL")
            }

            if (!placed) {
                try {
                    val intent = Intent(Intent.ACTION_CALL).apply {
                        data = Uri.parse("tel:${Uri.encode(phone)}")
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    startActivity(intent)
                    sendClientLog("ACTION_CALL_OK:$phone")
                } catch (e: Exception) {
                    Log.e(TAG, "ACTION_CALL failed: ${e.message}")
                    sendClientLog("DIAL_FAILED:${e.message}")
                    return@post
                }
            }
        }

        callKickoffJob?.cancel()
        callKickoffJob = scope.launch {
            delay(3000L)
            val isSaved = ContactManager.isNumberSaved(applicationContext, phone)
            sendControl(
                JSONObject().apply {
                    put("type", "CALL_STARTED")
                    put("phone_number", phone)
                    put("lead_name", leadName)
                    put("direction", direction)
                    put("channel", "SIM")
                    put("is_saved_in_contacts", isSaved)
                    if (prompt.isNotBlank()) put("message_prompt", prompt)
                }
            )
            startAudioStream()
            delay(1500L)
            enforceSpeakerphone()
        }
    }

    fun enforceSpeakerphone() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    am.setCommunicationDevice(speaker)
                }
            }
            for (stream in intArrayOf(
                AudioManager.STREAM_MUSIC,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.STREAM_ACCESSIBILITY
            )) {
                try {
                    val maxVol = am.getStreamMaxVolume(stream)
                    if (maxVol > 0) {
                        val targetVol = ((maxVol * 0.95).toInt()).coerceIn(1, maxVol)
                        am.setStreamVolume(stream, targetVol, 0)
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun queryCloudCheckCall(
        phone: String,
        isSaved: Boolean,
        direction: String,
        callerName: String
    ): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val baseUrl = prefs.getString(KEY_SERVER_URL, "")?.trim()?.trimEnd('/').orEmpty()
        val token = prefs.getString(KEY_AUTH_TOKEN, "")?.trim().orEmpty()
        if (baseUrl.isEmpty() || token.isEmpty()) return "IGNORE"

        val url = "$baseUrl/api/check-call" +
            "?number=${URLEncoder.encode(phone, "UTF-8")}" +
            "&is_saved=$isSaved" +
            "&direction=${URLEncoder.encode(direction, "UTF-8")}" +
            "&caller_name=${URLEncoder.encode(callerName, "UTF-8")}"

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "IGNORE"
                JSONObject(resp.body?.string().orEmpty()).optString("action", "IGNORE")
            }
        } catch (e: Exception) {
            Log.w(TAG, "check-call failed: ${e.message}")
            "IGNORE"
        }
    }

    @SuppressLint("MissingPermission")
    private fun hangUpSimDirect() {
        val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                @Suppress("DEPRECATION")
                tm.endCall()
            } catch (_: Exception) {}
        }
    }

    private fun sendClientLog(event: String) {
        sendControl(JSONObject().put("type", "CLIENT_LOG").put("event", event))
    }

    private fun triggerHardTakeoverAlert(leadName: String, reason: String) {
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
        } catch (_: Exception) {}

        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            activeRingtone?.stop()
            activeRingtone = RingtoneManager.getRingtone(applicationContext, uri)?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isLooping = true
                play()
            }
        } catch (_: Exception) {}

        val fullScreenIntent = Intent(this, LiveCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(LiveCallActivity.EXTRA_TAKEOVER_ALERT, true)
        }
        val fullScreenPending = PendingIntent.getActivity(
            this, 10, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val acceptPending = PendingIntent.getService(
            this, 11,
            Intent(this, BridgeForegroundService::class.java).apply { action = ACTION_ACCEPT_TAKEOVER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val skipPending = PendingIntent.getService(
            this, 12,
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
        } catch (_: Exception) {}
    }

    private fun notifyUiMeta() {
        uiListener?.onCallMetaUpdated(activeLeadName, activePhoneNumber, takeoverState, takeoverReason)
    }

    private fun promoteToForeground(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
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
            this, 0, Intent(this, LiveCallActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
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
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AI Calling Bridge Persistence", NotificationManager.IMPORTANCE_LOW)
        )
        val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val takeoverChannel = NotificationChannel(
            TAKEOVER_CHANNEL_ID, "Urgent Owner Call Takeover Alerts", NotificationManager.IMPORTANCE_HIGH
        ).apply {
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
        } catch (_: Exception) {}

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
        } catch (_: Exception) {}
    }

    private fun teardown() {
        callKickoffJob?.cancel()
        activeVoiceSession = false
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
