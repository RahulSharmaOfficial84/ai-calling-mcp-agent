# Open-Source Zero-Cost AI Calling & MCP Orchestration Agent (`ai-calling-mcp-agent`)

An open-source, modular, zero-budget AI voice calling agent and Model Context Protocol (MCP) automation system. It splits compute cleanly between a **<= 512MB RAM Python Cloud Engine** (Railway / Hostless.cloud) and a **non-rooted Android 8.0+ Companion Bridge** (Kotlin) so you pay **₹0 / $0** for cloud telephony APIs while conducting `<1.0s` latency natural voice calls via the **Gemini Multimodal Live API** (`bidiGenerateContent`) with automatic `<0.1s` multi-key failover.

> **IMPORTANT SAFETY & COMPLIANCE WARNING — USE AT YOUR OWN RISK**
>
> - **WhatsApp Automation & Ban Risk:** Automating outbound or inbound WhatsApp calls via Android's Accessibility Service may violate WhatsApp's Terms of Service. Sending unsolicited or bulk calls can result in **temporary or permanent suspension/ban** of your WhatsApp account. Use strictly for consented contacts, personal testing, or opt-in workflows, and **always at your own risk**.
> - **Telecom & Consent Compliance:** Comply with all local telemarketing, DND (Do Not Disturb), call-recording, and AI-disclosure laws in your jurisdiction before placing automated calls.
> - **Personal Safeguard:** Saved contacts are ignored by default (`Rule 01`) unless you explicitly create a time-limited, realistic conditional excuse rule (`Rule 03`).

## Key Capabilities

1. **Cloud Engine (`cloud-server/`)**
   - FastAPI + full-duplex WebSocket audio/control tunnel (`/ws/android-bridge`) running in `<= 512MB RAM`.
   - 4–5 key Gemini Live API pool with `<100ms` 429 failover (`gemini_rotator.py`).
   - Real-time Live Transcript streaming (`{"type": "transcript", "speaker": "LEAD"|"AI", "text": "..."}`) in `<200ms`.
   - Owner Escalation & Takeover Handoff (`request_owner_takeover` tool, 12-second timeout fallback, AI mute during human talk, and automated Hindi/Hinglish closing farewell or callback scheduling).
   - 4-rule deterministic contact filter (`rule_engine.py`), persistent APScheduler (`scheduler.py`), and Gemini Flash post-call Markdown Report Card generator (`post_call_analyzer.py`).
2. **Big-Business Only Browser MCP Add-on (`browser-mcp-addon/`)**
   - Strictly filters Google Maps leads (`maps_lead_scraper.py`): requires **30+ Google Reviews**, **4.0+ Star Rating**, **active Open status**, and **NO existing custom website** (empty or social-media-only links like Instagram/Facebook), prioritizing high-ticket categories (Clinics/Hospitals, Gyms, Showrooms, Coaching Institutes, Hotels, Real Estate, Agencies).
   - `dialer_bridge_tool.py` & `call_report_reader.py` connect directly to Gemini / Claude / ChatGPT via `mcp_config.json`.
3. **Production Android Companion App (`android-bridge/`)**
   - **WebRTC Native Audio SDK + Hardware DSP (`AudioStreamBridge.kt`):** `AcousticEchoCanceler` + `NoiseSuppressor` + `AutomaticGainControl` + real-time 16kHz PCM16 jitter buffer + adaptive Smart VAD with barge-in.
   - **Live Call Monitor & Owner Takeover (`LiveCallActivity.kt`):** Real-time chat-style transcript, `[ LISTEN LIVE ]` silent monitoring toggle, hard full-screen takeover alert (`USE_FULL_SCREEN_INTENT` + heavy vibration + ringtone) with `[ TAKE OVER CALL ]`, `[ SKIP / BUSY ]`, and `[ END TAKEOVER ]`.
   - **All-in-One Permission Checklist (`PermissionManager.kt` + `MainActivity.kt`):** Guides through all runtime permissions, Android 13/14+ *Allow Restricted Settings*, Accessibility, Notification Listener, Overlay, Battery Optimization, and Full-Screen Alerts.
   - **24/7 Anti-Kill Persistence:** `BridgeForegroundService` (`phoneCall|microphone|dataSync`) + `PARTIAL_WAKE_LOCK` + `WifiLock` + `BootReceiver` + 15-minute `WorkManager` watchdog (`BridgeWatchdogWorker`).
   - **GitHub Actions Auto-Build:** `.github/workflows/build-apk.yml` automatically builds `app-debug.apk` and `app-release-unsigned.apk` on every push.

## Quick Start

1. **Deploy Cloud Engine:** Copy `.env.example` to `.env` (set `GEMINI_API_KEYS` and `CLOUD_AUTH_TOKEN`) and deploy to Railway (`railway.json`) or Hostless.cloud (`cloud-server/Dockerfile`).
2. **Install Android Bridge APK:** Push to GitHub to download the auto-built APK from GitHub Actions (or run `./gradlew assembleDebug` inside `android-bridge/`), install on Android 8.0+, complete the 6-step Permission Checklist in the app, and start the 24/7 Foreground Bridge.
3. **Connect Browser MCP Add-on:** Register `browser-mcp-addon/mcp_config.json` in your MCP client alongside Clay Browser MCP.

## License

MIT License — see [LICENSE](LICENSE).
