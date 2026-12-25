package com.aicalling.bridge

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * CallNotificationListenerService
 * Detects incoming WhatsApp / WhatsApp Business voice call notifications instantly
 * and notifies CallAccessibilityService for zero-delay rule evaluation.
 */
class CallNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "CallNotifListener"
        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg !in WHATSAPP_PACKAGES) return

        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val isCallCategory = notification.category == Notification.CATEGORY_CALL
        val looksLikeIncomingCall = isCallCategory ||
            text.contains("Incoming voice call", ignoreCase = true) ||
            text.contains("Incoming call", ignoreCase = true)

        if (looksLikeIncomingCall && title.isNotEmpty()) {
            Log.i(TAG, "Detected incoming WhatsApp call notification from '$title'")
            CallAccessibilityService.instance?.onIncomingWhatsAppNotification(title)
        }
    }
}
