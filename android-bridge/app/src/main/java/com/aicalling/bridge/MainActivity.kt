package com.aicalling.bridge

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat

/**
 * MainActivity
 * Interactive Step-by-Step Permission Checklist (including USE_FULL_SCREEN_INTENT),
 * Android 13/14+ Restricted Settings Guide, 24/7 Foreground Bridge Controls,
 * and direct launcher to the Live Call Transcript & Takeover Monitor.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_RUNTIME_PERMS = 2001
    }

    private lateinit var urlInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var bridgeStatusView: TextView

    private lateinit var step1Status: TextView
    private lateinit var step2Status: TextView
    private lateinit var step3Status: TextView
    private lateinit var step4Status: TextView
    private lateinit var step5Status: TextView
    private lateinit var step6Status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
        val dp = resources.displayMetrics.density
        val pad = (18 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val header = TextView(this).apply {
            text = "AI Calling Bridge (Production)"
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
        }

        bridgeStatusView = TextView(this).apply {
            text = "Bridge Status: ${BridgeForegroundService.connectionStatus}"
            textSize = 14f
            setPadding(0, (8 * dp).toInt(), 0, (12 * dp).toInt())
        }

        val openLiveBtn = Button(this).apply {
            text = "[ OPEN LIVE CALL TRANSCRIPT & MONITOR ]"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, LiveCallActivity::class.java))
            }
        }

        root.addView(header)
        root.addView(bridgeStatusView)
        root.addView(openLiveBtn)
        root.addView(sectionTitle("1. Cloud Engine Connection", dp))

        urlInput = EditText(this).apply {
            hint = "Cloud Server URL (https://your-app.up.railway.app)"
            setText(prefs.getString(BridgeForegroundService.KEY_SERVER_URL, ""))
        }
        tokenInput = EditText(this).apply {
            hint = "CLOUD_AUTH_TOKEN (Bearer secret)"
            setText(prefs.getString(BridgeForegroundService.KEY_AUTH_TOKEN, ""))
        }

        val startBridgeBtn = Button(this).apply {
            text = "Save Config & Start 24/7 Foreground Bridge"
            setOnClickListener {
                val u = urlInput.text.toString().trim()
                val t = tokenInput.text.toString().trim()
                if (u.isEmpty() || t.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Enter both Cloud URL and Auth Token.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.edit()
                    .putString(BridgeForegroundService.KEY_SERVER_URL, u)
                    .putString(BridgeForegroundService.KEY_AUTH_TOKEN, t)
                    .putBoolean(BridgeForegroundService.KEY_AUTO_START, true)
                    .apply()
                BridgeForegroundService.start(this@MainActivity)
                refreshChecklist()
                Toast.makeText(this@MainActivity, "24/7 Foreground Bridge started.", Toast.LENGTH_SHORT).show()
            }
        }

        val stopBridgeBtn = Button(this).apply {
            text = "Stop Bridge Service"
            setOnClickListener {
                BridgeForegroundService.stop(this@MainActivity)
                refreshChecklist()
                Toast.makeText(this@MainActivity, "Bridge stopped.", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(urlInput)
        root.addView(tokenInput)
        root.addView(startBridgeBtn)
        root.addView(stopBridgeBtn)

        root.addView(sectionTitle("2. Mandatory Permissions Checklist", dp))

        step1Status = statusLabel(dp)
        val step1Btn = Button(this).apply {
            text = "Step 1: Grant Phone, Mic, Contacts & Bluetooth"
            setOnClickListener {
                val missing = PermissionManager.getMissingRuntimePermissions(this@MainActivity)
                if (missing.isEmpty()) {
                    Toast.makeText(this@MainActivity, "All runtime permissions granted!", Toast.LENGTH_SHORT).show()
                } else {
                    ActivityCompat.requestPermissions(this@MainActivity, missing.toTypedArray(), REQ_RUNTIME_PERMS)
                }
            }
        }
        root.addView(step1Status)
        root.addView(step1Btn)

        val restrictedGuide = TextView(this).apply {
            text = "Android 13/14+ Tip: If Accessibility or Notification Access is greyed out (Restricted Setting), tap 'Open App Info' -> 3-dot menu (top-right) -> 'Allow restricted settings'."
            textSize = 12.5f
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
        }
        val appInfoBtn = Button(this).apply {
            text = "Open App Info (Allow Restricted Settings)"
            setOnClickListener { PermissionManager.openAppInfoForRestrictedSettings(this@MainActivity) }
        }
        root.addView(restrictedGuide)
        root.addView(appInfoBtn)

        step2Status = statusLabel(dp)
        val step2Btn = Button(this).apply {
            text = "Step 2: Enable Accessibility Service (SIM + WhatsApp)"
            setOnClickListener { PermissionManager.openAccessibilitySettings(this@MainActivity) }
        }
        root.addView(step2Status)
        root.addView(step2Btn)

        step3Status = statusLabel(dp)
        val step3Btn = Button(this).apply {
            text = "Step 3: Enable Notification Listener (WhatsApp Calls)"
            setOnClickListener { PermissionManager.openNotificationListenerSettings(this@MainActivity) }
        }
        root.addView(step3Status)
        root.addView(step3Btn)

        step4Status = statusLabel(dp)
        val step4Btn = Button(this).apply {
            text = "Step 4: Allow Display Over Other Apps (Overlay)"
            setOnClickListener { PermissionManager.openOverlaySettings(this@MainActivity) }
        }
        root.addView(step4Status)
        root.addView(step4Btn)

        step5Status = statusLabel(dp)
        val step5Btn = Button(this).apply {
            text = "Step 5: Ignore Battery Optimizations (24/7 Anti-Kill)"
            setOnClickListener { PermissionManager.requestIgnoreBatteryOptimizations(this@MainActivity) }
        }
        root.addView(step5Status)
        root.addView(step5Btn)

        step6Status = statusLabel(dp)
        val step6Btn = Button(this).apply {
            text = "Step 6: Allow Full-Screen Takeover Alerts (Android 14+)"
            setOnClickListener { PermissionManager.openFullScreenIntentSettings(this@MainActivity) }
        }
        root.addView(step6Status)
        root.addView(step6Btn)

        setContentView(ScrollView(this).apply { addView(root) })
        refreshChecklist()
    }

    override fun onResume() {
        super.onResume()
        refreshChecklist()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshChecklist()
    }

    private fun refreshChecklist() {
        val status = PermissionManager.inspectAll(this)
        bridgeStatusView.text = "Bridge Status: ${BridgeForegroundService.connectionStatus} | Permissions: ${if (status.allReady) "ALL READY" else "ACTION NEEDED"}"

        setStepBadge(
            step1Status,
            status.runtimeGranted,
            if (status.runtimeGranted) "Step 1: Runtime Permissions [GRANTED]"
            else "Step 1: Runtime Permissions [MISSING ${status.missingRuntimePermissions.size}]"
        )
        setStepBadge(
            step2Status,
            status.accessibilityEnabled,
            "Step 2: Accessibility Service [${if (status.accessibilityEnabled) "ENABLED" else "REQUIRED"}]"
        )
        setStepBadge(
            step3Status,
            status.notificationListenerEnabled,
            "Step 3: Notification Listener [${if (status.notificationListenerEnabled) "ENABLED" else "REQUIRED"}]"
        )
        setStepBadge(
            step4Status,
            status.overlayEnabled,
            "Step 4: Display Over Other Apps [${if (status.overlayEnabled) "GRANTED" else "REQUIRED"}]"
        )
        setStepBadge(
            step5Status,
            status.batteryOptimizationIgnored,
            "Step 5: Battery Optimization Ignored [${if (status.batteryOptimizationIgnored) "GRANTED" else "REQUIRED"}]"
        )
        setStepBadge(
            step6Status,
            status.fullScreenIntentAllowed,
            "Step 6: Full-Screen Takeover Alerts [${if (status.fullScreenIntentAllowed) "GRANTED" else "REQUIRED"}]"
        )
    }

    private fun setStepBadge(tv: TextView, ok: Boolean, label: String) {
        tv.text = label
        tv.setTextColor(if (ok) Color.parseColor("#1B8A3D") else Color.parseColor("#C62828"))
    }

    private fun sectionTitle(text: String, dp: Float): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTypeface(null, Typeface.BOLD)
        setPadding(0, (16 * dp).toInt(), 0, (6 * dp).toInt())
    }

    private fun statusLabel(dp: Float): TextView = TextView(this).apply {
        textSize = 13.5f
        setTypeface(null, Typeface.BOLD)
        setPadding(0, (10 * dp).toInt(), 0, (2 * dp).toInt())
    }
}
