package com.aicalling.bridge

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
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
import java.util.concurrent.TimeUnit

/**
 * CallAccessibilityService
 * - Dynamically ensures TelephonyCallback registration even if permissions were granted AFTER service start
 * - Triggers CALL_STARTED + AudioStreamBridge on OFFHOOK with a reliable 4s outbound fallback
 * - Re-asserts speakerphone after InCallUI connects so AI voice & caller audio flow cleanly
 */
class CallAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "CallAccessibilitySvc"

        @Volatile
        var instance: CallAccessibilityService? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var pendingDirection: String = "INBOUND"
    @Volatile private var pendingChannel: String = "SIM"
    @Volatile private var pendingPhone: String = ""
    @Volatile private var pendingLeadName: String = ""
    @Volatile private var pendingMessagePrompt: String = ""
    @Volatile private var activeCallHandledByAi: Boolean = false
    @Volatile private var approvedIncomingWhatsAppCaller: String = ""

    private var telephonyCallback: Any? = null
    private var outboundFallbackJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ensureTelephonyMonitorRegistered()
        Log.i(TAG, "CallAccessibilityService connected.")
    }

    fun onIncomingWhatsAppNotification(callerLabel: String) {
        if (activeCallHandledByAi || callerLabel.isBlank()) return
        val isSaved = ContactManager.isNumberSaved(applicationContext, callerLabel)
        scope.launch {
            val decision = queryCloudCheckCall(
                phone = callerLabel,
                isSaved = isSaved,
                direction = "INBOUND",
                callerName = callerLabel
            )
            if (decision == "AUTO_HANDLE") {
                approvedIncomingWhatsAppCaller = callerLabel
                pendingChannel = "WHATSAPP"
                pendingDirection = "INBOUND"
                pendingPhone = callerLabel
                pendingLeadName = callerLabel
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return

        val root = rootInActiveWindow ?: return
        try {
            if (pendingChannel == "WHATSAPP" && pendingDirection != "INBOUND" &&
                pendingPhone.isNotEmpty() && !activeCallHandledByAi
            ) {
                val voiceCallNode = findClickableByTextOrDesc(root, listOf("Voice call", "Call"))
                if (voiceCallNode != null) {
                    voiceCallNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    startAiAudioSession()
                    return
                }
            }

            val answerNode = findClickableByTextOrDesc(root, listOf("Answer", "Accept"))
            if (answerNode != null && !activeCallHandledByAi) {
                if (approvedIncomingWhatsAppCaller.isNotEmpty()) {
                    approvedIncomingWhatsAppCaller = ""
                    answerNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    startAiAudioSession()
                    return
                }
                val callerLabel = extractFirstText(root)
                val isSaved = ContactManager.isNumberSaved(applicationContext, callerLabel)
                scope.launch {
                    val decision = queryCloudCheckCall(
                        phone = callerLabel,
                        isSaved = isSaved,
                        direction = "INBOUND",
                        callerName = callerLabel
                    )
                    if (decision == "AUTO_HANDLE") {
                        pendingChannel = "WHATSAPP"
                        pendingDirection = "INBOUND"
                        pendingPhone = callerLabel
                        pendingLeadName = callerLabel
                        answerNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        startAiAudioSession()
                    }
                }
            }
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    override fun onInterrupt() {
        stopAiAudioSession()
    }

    override fun onDestroy() {
        outboundFallbackJob?.cancel()
        stopAiAudioSession()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    fun handleCloudCommand(msg: JSONObject) {
        when (msg.optString("type").uppercase()) {
            "DIAL_OUTBOUND", "DIAL_REMINDER" -> {
                ensureTelephonyMonitorRegistered()
                val phone = msg.optString("phone_number")
                val leadName = msg.optString("lead_name", "Lead")
                val channel = msg.optString("channel", "SIM").uppercase()
                val direction = if (msg.optString("type").uppercase() == "DIAL_REMINDER") {
                    "REMINDER"
                } else {
                    "OUTBOUND"
                }
                pendingPhone = phone
                pendingLeadName = leadName
                pendingChannel = channel
                pendingDirection = direction
                pendingMessagePrompt = msg.optString("message_prompt", "")

                if (channel == "WHATSAPP") {
                    dialWhatsApp(phone)
                } else {
                    dialSim(phone)
                    // Guaranteed fallback: if OEM delays/suppresses TelephonyCallback OFFHOOK,
                    // start AI voice session & speakerphone after dialer launches
                    outboundFallbackJob?.cancel()
                    outboundFallbackJob = scope.launch {
                        delay(4000L)
                        if (!activeCallHandledByAi && pendingPhone.isNotBlank()) {
                            Log.i(TAG, "Outbound fallback triggering startAiAudioSession for $pendingPhone")
                            startAiAudioSession()
                        }
                    }
                }
            }

            "SAVE_CONTACT" -> {
                ContactManager.saveLeadContact(
                    applicationContext,
                    msg.optString("display_name", "Lead"),
                    msg.optString("phone_number", ""),
                    msg.optString("notes", "")
                )
            }

            "HANGUP_CALL" -> {
                hangUpActiveCall()
                stopAiAudioSession()
            }

            "IGNORE_CALL" -> {
                stopAiAudioSession()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun dialSim(phoneNumber: String) {
        try {
            val intent = Intent(Intent.ACTION_CALL).apply {
                data = Uri.parse("tel:${Uri.encode(phoneNumber)}")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed initiating SIM call to $phoneNumber", e)
        }
    }

    private fun dialWhatsApp(phoneNumber: String) {
        val digits = phoneNumber.replace(Regex("[^\\d]"), "")
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse("https://wa.me/$digits")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed opening WhatsApp deep link for $phoneNumber", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun acceptSimCall() {
        val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                @Suppress("DEPRECATION")
                tm.acceptRingingCall()
            } catch (e: Exception) {
                Log.e(TAG, "acceptRingingCall failed", e)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun hangUpActiveCall() {
        if (pendingChannel == "WHATSAPP") {
            val root = rootInActiveWindow
            if (root != null) {
                try {
                    findClickableByTextOrDesc(root, listOf("End call", "Hang up"))
                        ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } finally {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            }
            return
        }
        val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                @Suppress("DEPRECATION")
                tm.endCall()
            } catch (e: Exception) {
                Log.e(TAG, "endCall failed", e)
            }
        }
    }

    private fun startAiAudioSession() {
        if (activeCallHandledByAi) return
        activeCallHandledByAi = true
        outboundFallbackJob?.cancel()
        val isSaved = ContactManager.isNumberSaved(applicationContext, pendingPhone)
        BridgeForegroundService.instance?.sendControl(
            JSONObject().apply {
                put("type", "CALL_STARTED")
                put("phone_number", pendingPhone)
                put("lead_name", pendingLeadName)
                put("direction", pendingDirection)
                put("channel", pendingChannel)
                put("is_saved_in_contacts", isSaved)
                if (pendingMessagePrompt.isNotBlank()) {
                    put("message_prompt", pendingMessagePrompt)
                }
            }
        )
        BridgeForegroundService.instance?.startAudioStream()

        // Re-assert speakerphone after 1.5s so Android InCallUI does not reset audio routing
        scope.launch {
            delay(1500L)
            if (activeCallHandledByAi) {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    if (am != null) {
                        am.mode = AudioManager.MODE_IN_COMMUNICATION
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            val speaker = am.availableCommunicationDevices
                                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                            if (speaker != null) {
                                am.setCommunicationDevice(speaker)
                            }
                        }
                    }
                    BridgeForegroundService.instance?.enforceSpeakerphone()
                } catch (_: Exception) {}
            }
        }
    }

    private fun stopAiAudioSession() {
        outboundFallbackJob?.cancel()
        if (!activeCallHandledByAi) return
        activeCallHandledByAi = false
        BridgeForegroundService.instance?.stopAudioStream()
        BridgeForegroundService.instance?.sendControl(JSONObject().put("type", "CALL_ENDED"))
        pendingPhone = ""
        pendingLeadName = ""
        pendingMessagePrompt = ""
        approvedIncomingWhatsAppCaller = ""
    }

    private fun queryCloudCheckCall(
        phone: String,
        isSaved: Boolean,
        direction: String,
        callerName: String
    ): String {
        val prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
        val baseUrl = prefs.getString(BridgeForegroundService.KEY_SERVER_URL, "")?.trim()?.trimEnd('/').orEmpty()
        val token = prefs.getString(BridgeForegroundService.KEY_AUTH_TOKEN, "")?.trim().orEmpty()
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
            Log.w(TAG, "check-call failed (defaulting to IGNORE for safety): ${e.message}")
            "IGNORE"
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureTelephonyMonitorRegistered() {
        if (telephonyCallback != null) return
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleSimCallState(state, pendingPhone)
                }
            }
            try {
                tm.registerTelephonyCallback(mainExecutor, cb)
                telephonyCallback = cb
                Log.i(TAG, "TelephonyCallback registered successfully.")
            } catch (e: Exception) {
                Log.w(TAG, "TelephonyCallback registration deferred: ${e.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleSimCallState(state, phoneNumber.orEmpty())
                }
            }
            try {
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                telephonyCallback = listener
            } catch (e: Exception) {
                Log.w(TAG, "PhoneStateListener registration deferred: ${e.message}")
            }
        }
    }

    private fun handleSimCallState(state: Int, incomingNumber: String) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                val number = incomingNumber.ifBlank { pendingPhone }
                val savedName = ContactManager.lookupContactName(applicationContext, number)
                val isSaved = savedName != null
                scope.launch {
                    val action = queryCloudCheckCall(
                        phone = number,
                        isSaved = isSaved,
                        direction = "INBOUND",
                        callerName = savedName.orEmpty()
                    )
                    if (action == "AUTO_HANDLE") {
                        pendingPhone = number
                        pendingLeadName = savedName ?: "Caller"
                        pendingChannel = "SIM"
                        pendingDirection = "INBOUND"
                        acceptSimCall()
                    }
                }
            }

            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (pendingPhone.isNotBlank()) {
                    startAiAudioSession()
                }
            }

            TelephonyManager.CALL_STATE_IDLE -> {
                stopAiAudioSession()
            }
        }
    }

    private fun findClickableByTextOrDesc(
        root: AccessibilityNodeInfo,
        targets: List<String>
    ): AccessibilityNodeInfo? {
        for (target in targets) {
            val byText = root.findAccessibilityNodeInfosByText(target)
            for (node in byText) {
                val clickable = findClickableAncestor(node)
                if (clickable != null) return clickable
            }
        }
        return null
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable) return cur
            cur = cur.parent
            depth++
        }
        return null
    }

    private fun extractFirstText(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() && text.length > 2) return text
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = extractFirstText(child)
            @Suppress("DEPRECATION")
            child.recycle()
            if (res.isNotEmpty()) return res
        }
        return ""
    }
}
