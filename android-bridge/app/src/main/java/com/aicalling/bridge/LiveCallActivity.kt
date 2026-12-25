package com.aicalling.bridge

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.CountDownTimer
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * LiveCallActivity
 * Real-time Chat-Style Live Call Transcript Monitor + `[ LISTEN LIVE ]` silent monitor toggle
 * + Hard Full-Screen Owner Takeover Handoff UI (`[ TAKE OVER CALL ]`, `[ SKIP / BUSY ]`, `[ END TAKEOVER ]`).
 */
class LiveCallActivity : AppCompatActivity(), BridgeForegroundService.LiveUiListener {

    companion object {
        const val EXTRA_TAKEOVER_ALERT = "extra_takeover_alert"
    }

    private lateinit var callerHeader: TextView
    private lateinit var callStateBadge: TextView
    private lateinit var listenLiveBtn: Button

    // Takeover Alert Banner (12-second countdown + TAKE OVER / SKIP)
    private lateinit var takeoverAlertBox: LinearLayout
    private lateinit var takeoverReasonText: TextView
    private lateinit var takeoverCountdownText: TextView

    // Active Owner Takeover Banner ([ END TAKEOVER ])
    private lateinit var ownerActiveBox: LinearLayout

    // Live chat-style transcript feed
    private lateinit var transcriptScroll: ScrollView
    private lateinit var transcriptContainer: LinearLayout

    private var countdownTimer: CountDownTimer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        callerHeader = TextView(this).apply {
            text = "Live Call Monitor"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
        }

        callStateBadge = TextView(this).apply {
            text = "Waiting for active call..."
            textSize = 13.5f
            setPadding(0, (4 * dp).toInt(), 0, (10 * dp).toInt())
        }

        listenLiveBtn = Button(this).apply {
            updateListenButtonText(this)
            setOnClickListener {
                val next = !BridgeForegroundService.listenLiveEnabled
                BridgeForegroundService.instance?.setListenLive(next)
                updateListenButtonText(this)
            }
        }

        // --- Takeover Request Alert Banner ---
        takeoverAlertBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#B71C1C"))
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }
        val alertTitle = TextView(this).apply {
            text = "OWNER TAKEOVER REQUESTED!"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        takeoverReasonText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
        }
        takeoverCountdownText = TextView(this).apply {
            text = "Auto-skipping in 12s..."
            textSize = 13f
            setTextColor(Color.parseColor("#FFCDD2"))
            setPadding(0, 0, 0, (10 * dp).toInt())
        }
        val takeOverBtn = Button(this).apply {
            text = "[ TAKE OVER CALL ]"
            setBackgroundColor(Color.parseColor("#1B8A3D"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                cancelCountdown()
                BridgeForegroundService.instance?.acceptOwnerTakeover()
            }
        }
        val skipBusyBtn = Button(this).apply {
            text = "[ SKIP / BUSY ]"
            setBackgroundColor(Color.parseColor("#424242"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                cancelCountdown()
                BridgeForegroundService.instance?.skipOwnerTakeover()
            }
        }
        takeoverAlertBox.addView(alertTitle)
        takeoverAlertBox.addView(takeoverReasonText)
        takeoverAlertBox.addView(takeoverCountdownText)
        takeoverAlertBox.addView(takeOverBtn)
        takeoverAlertBox.addView(skipBusyBtn)

        // --- Owner Speaking Banner ([ END TAKEOVER ]) ---
        ownerActiveBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1B5E20"))
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }
        val ownerTitle = TextView(this).apply {
            text = "YOU ARE LIVE ON THE CALL (AI MUTED)"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, (10 * dp).toInt())
        }
        val endTakeoverBtn = Button(this).apply {
            text = "[ END TAKEOVER ]  (AI Farewell & Hang Up)"
            setBackgroundColor(Color.parseColor("#D32F2F"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                BridgeForegroundService.instance?.endOwnerTakeover()
            }
        }
        ownerActiveBox.addView(ownerTitle)
        ownerActiveBox.addView(endTakeoverBtn)

        // --- Chat-style Live Transcript ---
        val txTitle = TextView(this).apply {
            text = "Live Call Transcript"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (14 * dp).toInt(), 0, (6 * dp).toInt())
        }

        transcriptContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (4 * dp).toInt(), 0, (24 * dp).toInt())
        }
        transcriptScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(transcriptContainer)
        }

        root.addView(callerHeader)
        root.addView(callStateBadge)
        root.addView(listenLiveBtn)
        root.addView(takeoverAlertBox)
        root.addView(ownerActiveBox)
        root.addView(txTitle)
        root.addView(transcriptScroll)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        BridgeForegroundService.uiListener = this
        onCallMetaUpdated(
            BridgeForegroundService.activeLeadName,
            BridgeForegroundService.activePhoneNumber,
            BridgeForegroundService.takeoverState,
            BridgeForegroundService.takeoverReason
        )
        onTranscriptUpdated(BridgeForegroundService.liveTranscript.toList())
    }

    override fun onPause() {
        super.onPause()
        if (BridgeForegroundService.uiListener === this) {
            BridgeForegroundService.uiListener = null
        }
    }

    override fun onDestroy() {
        cancelCountdown()
        super.onDestroy()
    }

    override fun onTranscriptUpdated(entries: List<BridgeForegroundService.TranscriptEntry>) {
        runOnUiThread {
            val dp = resources.displayMetrics.density
            transcriptContainer.removeAllViews()
            if (entries.isEmpty()) {
                transcriptContainer.addView(TextView(this).apply {
                    text = "Live captions will appear here in real time (<200ms) once speech begins..."
                    textSize = 13.5f
                })
                return@runOnUiThread
            }
            for (item in entries) {
                val isAi = item.speaker.equals("AI", ignoreCase = true)
                val bubble = TextView(this).apply {
                    text = "${if (isAi) "AI" else "LEAD"}: ${item.text}"
                    textSize = 14.5f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(
                        if (isAi) Color.parseColor("#1565C0") else Color.parseColor("#37474F")
                    )
                    setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        gravity = if (isAi) Gravity.END else Gravity.START
                        bottomMargin = (8 * dp).toInt()
                    }
                }
                transcriptContainer.addView(bubble)
            }
            transcriptScroll.post { transcriptScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    override fun onCallMetaUpdated(
        leadName: String,
        phoneNumber: String,
        state: BridgeForegroundService.TakeoverState,
        reason: String
    ) {
        runOnUiThread {
            callerHeader.text = if (phoneNumber.isNotBlank()) "$leadName ($phoneNumber)" else leadName
            callStateBadge.text = "Status: $state | Bridge: ${BridgeForegroundService.connectionStatus}"

            when (state) {
                BridgeForegroundService.TakeoverState.ALERTING -> {
                    takeoverReasonText.text = reason
                    takeoverAlertBox.visibility = View.VISIBLE
                    ownerActiveBox.visibility = View.GONE
                    startTakeoverCountdown()
                }
                BridgeForegroundService.TakeoverState.OWNER_ACTIVE -> {
                    cancelCountdown()
                    takeoverAlertBox.visibility = View.GONE
                    ownerActiveBox.visibility = View.VISIBLE
                }
                BridgeForegroundService.TakeoverState.IDLE -> {
                    cancelCountdown()
                    takeoverAlertBox.visibility = View.GONE
                    ownerActiveBox.visibility = View.GONE
                }
            }
        }
    }

    private fun startTakeoverCountdown() {
        if (countdownTimer != null) return
        countdownTimer = object : CountDownTimer(12_000L, 1_000L) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = (millisUntilFinished / 1000L) + 1
                takeoverCountdownText.text = "Auto-skipping to AI callback in ${sec}s..."
            }

            override fun onFinish() {
                countdownTimer = null
                if (BridgeForegroundService.takeoverState == BridgeForegroundService.TakeoverState.ALERTING) {
                    BridgeForegroundService.instance?.skipOwnerTakeover()
                }
            }
        }.start()
    }

    private fun cancelCountdown() {
        countdownTimer?.cancel()
        countdownTimer = null
    }

    private fun updateListenButtonText(btn: Button) {
        val active = BridgeForegroundService.listenLiveEnabled
        btn.text = if (active) "[ LISTEN LIVE: ON ]" else "[ LISTEN LIVE: OFF ]"
    }
}
