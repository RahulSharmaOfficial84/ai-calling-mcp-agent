package com.aicalling.bridge

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebSocketClient
 * Persistent full-duplex binary (16kHz PCM16 audio) + JSON control tunnel
 * to `/ws/android-bridge` on the Cloud Engine, with exponential backoff reconnection.
 */
class WebSocketClient(
    private val serverBaseUrl: String,
    private val authToken: String,
    private val onControlMessage: (JSONObject) -> Unit,
    private val onDownlinkAudio: (ByteArray) -> Unit,
    private val onConnectionStateChanged: (Boolean, String) -> Unit
) {
    companion object {
        private const val TAG = "WebSocketClient"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var ws: WebSocket? = null
    private val shouldReconnect = AtomicBoolean(false)
    private var reconnectJob: Job? = null
    private var backoffMs: Long = 1500L

    fun connect() {
        shouldReconnect.set(true)
        openSocket()
    }

    fun disconnect() {
        shouldReconnect.set(false)
        reconnectJob?.cancel()
        ws?.close(1000, "User disconnected")
        ws = null
        onConnectionStateChanged(false, "Disconnected")
    }

    fun isConnected(): Boolean = ws != null

    fun sendControl(json: JSONObject): Boolean {
        val active = ws ?: return false
        return active.send(json.toString())
    }

    fun sendPcmAudio(pcm16Frame: ByteArray): Boolean {
        val active = ws ?: return false
        if (pcm16Frame.isEmpty()) return false
        return active.send(pcm16Frame.toByteString(0, pcm16Frame.size))
    }

    private fun buildWsUrl(): String {
        val trimmed = serverBaseUrl.trim().trimEnd('/')
        val wsBase = when {
            trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
            trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
            trimmed.startsWith("wss://") || trimmed.startsWith("ws://") -> trimmed
            else -> "wss://$trimmed"
        }
        return "$wsBase/ws/android-bridge"
    }

    private fun openSocket() {
        val wsUrl = buildWsUrl()
        val request = Request.Builder()
            .url(wsUrl)
            .addHeader("Authorization", "Bearer $authToken")
            .build()

        onConnectionStateChanged(false, "Connecting to $wsUrl...")
        client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ws = webSocket
                backoffMs = 1500L
                Log.i(TAG, "Connected to Cloud Engine WS")
                onConnectionStateChanged(true, "Connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    onControlMessage(obj)
                } catch (e: Exception) {
                    Log.w(TAG, "Malformed JSON control frame: $text", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                onDownlinkAudio(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (ws === webSocket) ws = null
                onConnectionStateChanged(false, "Closed ($code): $reason")
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (ws === webSocket) ws = null
                Log.e(TAG, "WS failure: ${t.message}")
                onConnectionStateChanged(false, "Reconnecting: ${t.message ?: "network error"}")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val wait = backoffMs
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            delay(wait)
            if (isActive && shouldReconnect.get()) {
                openSocket()
            }
        }
    }
}
