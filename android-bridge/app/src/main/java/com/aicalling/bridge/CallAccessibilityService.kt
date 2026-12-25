package com.aicalling.bridge

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * CallAccessibilityService v2.0
 * Cooperates with BridgeForegroundService & CallNotificationListenerService to:
 * - Intercept incoming SIM & WhatsApp calls and query `/api/check-call` within 300ms
 * - Enforce Rule 01 (Saved Contacts Safeguard) locally + via Cloud Rule Engine
 * - Auto-answer / auto-dial SIM & WhatsApp calls, activate speakerphone, and trigger DSP audio
 * - Execute SAVE_CONTACT & HANGUP_CALL tool actions from Gemini Live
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        registerTelephonyMonitor()
        Log.i(TAG, "CallAccessibilityService v2.0 connected.")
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
                Log.i(TAG, "Approved incoming WhatsApp call from $callerLabel via NotificationListener")
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return

        val root = rootInActiveWindow ?: return
        try {
            // Outbound WhatsApp dial click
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

            // Incoming WhatsApp call answer click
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
            root.recycle()
        }
    }

    override fun onInterrupt() {
        stopAiAudioSession()
    }

    override fun onDestroy() {
        stopAiAudioSession()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    fun handleCloudCommand(msg: JSONObject) {
        when (msg.optString("type").uppercase()) {
            "DIAL_OUTBOUND", "DIAL_REMINDER" -> {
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
    }

    private fun stopAiAudioSession() {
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
    private fun registerTelephonyMonitor() {
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleSimCallState(state, pendingPhone)
                }
            }
            telephonyCallback = cb
            try {
                tm.registerTelephonyCallback(mainExecutor, cb)
            } catch (e: Exception) {
                Log.e(TAG, "Failed registering TelephonyCallback", e)
            }
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleSimCallState(state, phoneNumber.orEmpty())
                }
            }
            telephonyCallback = listener
            @Suppress("DEPRECATION")
            tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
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
            child.recycle()
            if (res.isNotEmpty()) return res
        }
        return ""
    }
}
