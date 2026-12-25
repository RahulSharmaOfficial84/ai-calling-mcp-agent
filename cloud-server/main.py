"""
Cloud Engine Entrypoint (Module 3.1 - 3.4):
- FastAPI REST API + Full-Duplex WebSocket Audio/Control Tunnel (`/ws/android-bridge`)
- Real-time Live Transcript streaming (<200ms) to Android LiveCallActivity
- Owner Escalation & Seamless Takeover Handoff (`TAKEOVER_REQUEST`, `TAKEOVER_ACTIVE`,
  `TAKEOVER_ENDED`, `TAKEOVER_SKIPPED` with 12-second auto-timeout fallback)
- Auto-greeting kick-off on CALL_STARTED + `/health` live diagnostic telemetry.
"""

from __future__ import annotations

import asyncio
import hmac
import json
import logging
import os
import time
import uuid
from contextlib import asynccontextmanager
from typing import Any, Dict, List, Optional

from dotenv import load_dotenv
from fastapi import Depends, FastAPI, Header, HTTPException, Query, WebSocket, WebSocketDisconnect
from pydantic import BaseModel, Field

from database import Database, normalize_phone
from gemini_rotator import GeminiKeyRotator, GeminiLiveBridgeSession
from post_call_analyzer import PostCallAnalyzer
from rule_engine import RuleEngine
from scheduler import CallScheduler

load_dotenv()

logging.basicConfig(
    level=os.getenv("LOG_LEVEL", "INFO"),
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger("cloud_main")

CLOUD_AUTH_TOKEN = os.getenv("CLOUD_AUTH_TOKEN", "").strip()
USER_SECONDARY_NUMBER = os.getenv("USER_SECONDARY_NUMBER", "").strip()

OWNER_ESCALATION_INSTRUCTION = (
    "\n\nOWNER ESCALATION RULE: Whenever the lead asks to speak directly with the owner or developer "
    "(e.g., 'Owner se baat karao', 'Developer se baat karni hai', 'Boss se baat karwao'), you MUST "
    "immediately respond politely in Hindi/Hinglish: "
    "'Ek minute sir, main check karta hoon ki sir abhi online hain ya nahi, aapko connect karte hain...' "
    "and simultaneously call the `request_owner_takeover` tool with the reason."
)

INITIAL_GREETING_DIRECTIVE = (
    "The phone call has just connected. Immediately speak your first warm greeting in natural "
    "Hindi/Hinglish right now (do not wait for the other person to speak first)."
)

TAKEOVER_FAREWELL_DIRECTIVE = (
    "The owner has finished speaking with the client and handed the call back to you. "
    "Immediately speak this exact polite closing farewell in Hindi/Hinglish: "
    "'Apna keemti samay dekar humse baat karne ke liye dhanyavaad sir, aapka din shubh ho!' "
    "and immediately call `end_call(outcome='COMPLETED', summary='Owner takeover completed and polite farewell delivered')`."
)

TAKEOVER_SKIPPED_DIRECTIVE = (
    "The owner is currently busy and could not join the call. Immediately resume the conversation "
    "and speak this exact polite message in Hindi/Hinglish: "
    "'Sir, abhi sir doosri meeting mein busy hain. Aap bata dijiye aap kis exact time par free rahenge, "
    "usi samay par hum aapko call kar lenge taaki aapka time waste na ho.' "
    "Listen carefully for the exact date/time the lead gives and immediately call `schedule_callback`."
)

db = Database()
rotator = GeminiKeyRotator()
rule_engine = RuleEngine(db)
analyzer = PostCallAnalyzer(db, rotator)


class AndroidBridgeHub:
    """Manages the active Android Companion App WebSocket tunnel and active voice session."""

    def __init__(self) -> None:
        self.android_ws: Optional[WebSocket] = None
        self.connected_at: Optional[float] = None
        self.active_call: Optional[Dict[str, Any]] = None
        self.live_session: Optional[GeminiLiveBridgeSession] = None
        self.takeover_timeout_task: Optional[asyncio.Task] = None
        self.last_event: str = "IDLE"
        self.last_error: Optional[str] = None
        self._send_lock = asyncio.Lock()

    @property
    def is_connected(self) -> bool:
        return self.android_ws is not None

    def cancel_takeover_timer(self) -> None:
        if self.takeover_timeout_task and not self.takeover_timeout_task.done():
            self.takeover_timeout_task.cancel()
        self.takeover_timeout_task = None

    async def send_control(self, payload: Dict[str, Any]) -> bool:
        ws = self.android_ws
        if ws is None:
            return False
        async with self._send_lock:
            try:
                await ws.send_text(json.dumps(payload))
                return True
            except Exception as exc:
                logger.error("Failed sending control frame to Android: %s", exc)
                return False

    async def send_audio(self, pcm_16k: bytes) -> None:
        ws = self.android_ws
        if ws is None or not pcm_16k:
            return
        async with self._send_lock:
            try:
                await ws.send_bytes(pcm_16k)
            except Exception as exc:
                logger.warning("Failed sending downlink audio frame: %s", exc)

    async def dispatch_outbound_job(self, job: Dict[str, Any]) -> bool:
        cmd_type = "DIAL_REMINDER" if job.get("job_type") == "PERSONAL_REMINDER" else "DIAL_OUTBOUND"
        return await self.send_control(
            {
                "type": cmd_type,
                "job_id": job.get("id"),
                "phone_number": job.get("target_number"),
                "lead_name": job.get("target_name") or "Lead",
                "channel": job.get("channel", "SIM"),
                "message_prompt": job.get("message_prompt", ""),
            }
        )


hub = AndroidBridgeHub()
call_scheduler = CallScheduler(db=db, dispatch_callback=hub.dispatch_outbound_job)


@asynccontextmanager
async def lifespan(_app: FastAPI):
    await db.init()
    await call_scheduler.start()
    logger.info("AI Calling Cloud Engine started (keys=%d).", rotator.total_keys)
    yield
    hub.cancel_takeover_timer()
    if hub.live_session:
        await hub.live_session.close()
    await call_scheduler.shutdown()


app = FastAPI(
    title="AI Calling & MCP Orchestration Cloud Engine",
    version="2.0.0",
    lifespan=lifespan,
)


def verify_bearer(authorization: Optional[str] = Header(default=None)) -> None:
    if not CLOUD_AUTH_TOKEN:
        raise HTTPException(status_code=503, detail="CLOUD_AUTH_TOKEN is not configured on server.")
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="Missing Bearer token.")
    token = authorization[7:].strip()
    if not hmac.compare_digest(token, CLOUD_AUTH_TOKEN):
        raise HTTPException(status_code=401, detail="Invalid Bearer token.")


class LeadInput(BaseModel):
    name: str
    phone: str
    category: str = ""
    address: str = ""
    filter_tag: str = "default"


class LeadsBatchRequest(BaseModel):
    leads: List[LeadInput]
    filter_tag: str = "default"


class DispatchCampaignRequest(BaseModel):
    filter_tag: str = "default"
    channel: str = "SIM"
    limit: int = Field(default=5, ge=1, le=50)


class ContactRuleRequest(BaseModel):
    target_name: str
    phone_number: str
    excuse_prompt: str
    max_call_count: int = Field(default=1, ge=1, le=10)
    expires_in_days: int = Field(default=3, ge=1, le=30)
    expires_at_iso: Optional[str] = None


class ReminderRequest(BaseModel):
    trigger_time_iso: str
    reminder_message: str
    target_number: Optional[str] = None
    channel: str = "SIM"


@app.get("/health")
async def health() -> Dict[str, Any]:
    return {
        "ok": True,
        "service": "ai-calling-mcp-agent",
        "version": "2.0.0",
        "android_connected": hub.is_connected,
        "active_call_id": hub.active_call["call_id"] if hub.active_call else None,
        "last_event": hub.last_event,
        "last_error": hub.last_error,
        "gemini_keys": rotator.health_snapshot(),
    }


@app.get("/api/check-call", dependencies=[Depends(verify_bearer)])
async def api_check_call(
    number: str = Query(..., description="Incoming or outbound phone number"),
    is_saved: bool = Query(default=False, description="True if present in Android address book"),
    direction: str = Query(default="INBOUND"),
    caller_name: str = Query(default=""),
) -> Dict[str, Any]:
    decision = await rule_engine.evaluate_call(
        phone_number=number,
        is_saved_in_contacts=is_saved,
        direction=direction,
        caller_name=caller_name,
    )
    return decision.to_dict()


@app.post("/api/leads", dependencies=[Depends(verify_bearer)])
async def api_save_leads(req: LeadsBatchRequest) -> Dict[str, Any]:
    count = await db.upsert_leads([l.model_dump() for l in req.leads], filter_tag=req.filter_tag)
    return {"ok": True, "saved_count": count, "filter_tag": req.filter_tag}


@app.post("/api/campaigns/dispatch", dependencies=[Depends(verify_bearer)])
async def api_dispatch_campaign(req: DispatchCampaignRequest) -> Dict[str, Any]:
    if not hub.is_connected:
        raise HTTPException(status_code=503, detail="Android Companion Bridge is offline.")
    leads = await db.get_pending_leads(filter_tag=req.filter_tag, limit=req.limit)
    if not leads:
        return {"ok": True, "dispatched": 0, "message": "No pending leads found."}

    first = leads[0]
    await db.update_lead_status(first["phone_number"], "QUEUED")
    hub.last_event = f"DISPATCHED:{first['phone_number']}"
    sent = await hub.send_control(
        {
            "type": "DIAL_OUTBOUND",
            "phone_number": first["phone_number"],
            "lead_name": first["business_name"],
            "channel": req.channel.upper(),
            "queue_remaining": len(leads) - 1,
        }
    )
    return {
        "ok": sent,
        "dispatched": 1 if sent else 0,
        "active_lead": first["business_name"],
        "phone_number": first["phone_number"],
        "queued_count": len(leads),
    }


@app.post("/api/rules", dependencies=[Depends(verify_bearer)])
async def api_create_rule(req: ContactRuleRequest) -> Dict[str, Any]:
    try:
        rule = await rule_engine.set_excuse_rule(
            target_name=req.target_name,
            phone_number=req.phone_number,
            excuse_prompt=req.excuse_prompt,
            max_call_count=req.max_call_count,
            expires_in_days=req.expires_in_days,
            expires_at_iso=req.expires_at_iso,
        )
        return {"ok": True, "rule": rule}
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.get("/api/rules", dependencies=[Depends(verify_bearer)])
async def api_list_rules() -> Dict[str, Any]:
    return {"ok": True, "rules": await db.list_active_rules()}


@app.post("/api/reminders", dependencies=[Depends(verify_bearer)])
async def api_create_reminder(req: ReminderRequest) -> Dict[str, Any]:
    target = normalize_phone(req.target_number or USER_SECONDARY_NUMBER)
    if not target:
        raise HTTPException(status_code=400, detail="Provide target_number or configure USER_SECONDARY_NUMBER.")
    job = await call_scheduler.schedule_personal_reminder(
        target_number=target,
        trigger_time_iso=req.trigger_time_iso,
        reminder_message=req.reminder_message,
        channel=req.channel,
    )
    return {"ok": True, "job": job}


@app.get("/api/reports", dependencies=[Depends(verify_bearer)])
async def api_get_reports(limit: int = Query(default=5, ge=1, le=50)) -> Dict[str, Any]:
    reports = await db.get_recent_reports(limit=limit)
    return {"ok": True, "count": len(reports), "reports": reports}


@app.websocket("/ws/android-bridge")
async def android_bridge_ws(ws: WebSocket) -> None:
    auth_header = ws.headers.get("authorization", "")
    if not CLOUD_AUTH_TOKEN or not auth_header.startswith("Bearer ") or not hmac.compare_digest(
        auth_header[7:].strip(), CLOUD_AUTH_TOKEN
    ):
        await ws.close(code=4001, reason="Unauthorized")
        return

    await ws.accept()
    hub.android_ws = ws
    hub.connected_at = time.time()
    hub.last_event = "ANDROID_CONNECTED"
    logger.info("Android Companion Bridge connected.")

    try:
        while True:
            packet = await ws.receive()
            if packet["type"] == "websocket.disconnect":
                break

            if packet.get("bytes"):
                if hub.live_session is not None:
                    await hub.live_session.send_pcm16_audio(packet["bytes"])
                continue

            if packet.get("text"):
                msg = json.loads(packet["text"])
                await _handle_android_control(msg)
    except WebSocketDisconnect:
        logger.info("Android Companion Bridge disconnected.")
    except Exception as exc:
        hub.last_error = f"WS error: {exc}"
        logger.error("Android WS error: %s", exc)
    finally:
        await _finalize_active_call_if_any()
        if hub.android_ws is ws:
            hub.android_ws = None
            hub.connected_at = None


async def _trigger_takeover_skipped(call_id: str) -> None:
    hub.cancel_takeover_timer()
    if hub.active_call is None or hub.active_call.get("call_id") != call_id:
        return
    if hub.live_session is not None:
        hub.live_session.set_muted(False)
        await hub.live_session.inject_system_directive(TAKEOVER_SKIPPED_DIRECTIVE)
    logger.info("Takeover skipped/timed out for Call #%s -> AI resuming with callback prompt.", call_id)


async def _handle_android_control(msg: Dict[str, Any]) -> None:
    msg_type = str(msg.get("type", "")).upper()
    hub.last_event = msg_type

    if msg_type == "PING":
        await hub.send_control({"type": "PONG", "ts": int(time.time() * 1000)})
        return

    if msg_type == "TAKEOVER_ACTIVE":
        hub.cancel_takeover_timer()
        if hub.live_session is not None:
            hub.live_session.set_muted(True)
        await hub.send_control({"type": "TAKEOVER_CONFIRMED", "status": "OWNER_SPEAKING"})
        return

    if msg_type == "TAKEOVER_ENDED":
        hub.cancel_takeover_timer()
        if hub.live_session is not None:
            hub.live_session.set_muted(False)
            await hub.live_session.inject_system_directive(TAKEOVER_FAREWELL_DIRECTIVE)
        return

    if msg_type == "TAKEOVER_SKIPPED":
        active_id = hub.active_call["call_id"] if hub.active_call else ""
        await _trigger_takeover_skipped(active_id)
        return

    if msg_type == "CALL_STARTED":
        await _finalize_active_call_if_any()
        phone = normalize_phone(str(msg.get("phone_number", "")))
        direction = str(msg.get("direction", "OUTBOUND")).upper()
        channel = str(msg.get("channel", "SIM")).upper()
        is_saved = bool(msg.get("is_saved_in_contacts", False))
        caller_name = str(msg.get("lead_name", ""))
        reminder_msg = msg.get("message_prompt")

        decision = await rule_engine.evaluate_call(
            phone_number=phone,
            is_saved_in_contacts=is_saved,
            direction=direction,
            caller_name=caller_name,
            reminder_message=reminder_msg if direction == "REMINDER" else None,
        )
        if decision.action != "AUTO_HANDLE":
            hub.last_event = f"IGNORED:{decision.reason}"
            await hub.send_control({"type": "IGNORE_CALL", "reason": decision.reason})
            return

        call_id = uuid.uuid4().hex[:8].upper()
        hub.active_call = {
            "call_id": call_id,
            "phone_number": phone,
            "lead_name": decision.lead_name,
            "direction": direction,
            "channel": channel,
            "rule_id": decision.rule_id,
            "started_at": time.time(),
        }

        async def handle_live_transcript(speaker: str, text: str) -> None:
            await hub.send_control(
                {
                    "type": "transcript",
                    "speaker": speaker,
                    "text": text,
                    "call_id": call_id,
                    "ts": int(time.time() * 1000),
                }
            )

        async def handle_gemini_tool(fn_name: str, fn_args: Dict[str, Any]) -> Dict[str, Any]:
            if fn_name == "mark_lead_interested":
                b_name = str(fn_args.get("business_name") or decision.lead_name).strip()
                reqs = str(fn_args.get("requirements") or "").strip()
                await db.update_lead_status(phone, "INTERESTED", notes=reqs)
                await hub.send_control(
                    {
                        "type": "SAVE_CONTACT",
                        "display_name": f"Lead - {b_name}",
                        "phone_number": phone,
                        "notes": reqs,
                    }
                )
                return {"status": "saved_to_google_contacts", "display_name": f"Lead - {b_name}"}

            if fn_name == "schedule_callback":
                cb_iso = str(fn_args.get("callback_time_iso", ""))
                reason = str(fn_args.get("reason", "Callback requested by lead"))
                job = await call_scheduler.schedule_callback(
                    target_number=phone,
                    trigger_time_iso=cb_iso,
                    lead_name=decision.lead_name,
                    notes=reason,
                    channel=channel,
                )
                return {"status": "callback_scheduled", "job_id": job["id"], "trigger_time": cb_iso}

            if fn_name == "request_owner_takeover":
                reason = str(fn_args.get("reason", "Lead requested to speak with owner/developer")).strip()
                await hub.send_control(
                    {
                        "type": "TAKEOVER_REQUEST",
                        "call_id": call_id,
                        "lead_name": decision.lead_name,
                        "phone_number": phone,
                        "reason": reason,
                        "timeout_sec": 12,
                    }
                )
                hub.cancel_takeover_timer()

                async def _timeout_watcher() -> None:
                    await asyncio.sleep(12.0)
                    await _trigger_takeover_skipped(call_id)

                hub.takeover_timeout_task = asyncio.create_task(_timeout_watcher())
                return {"status": "owner_alert_sent", "timeout_sec": 12}

            if fn_name == "end_call":
                outcome = str(fn_args.get("outcome", "COMPLETED")).upper()
                if outcome == "NOT_INTERESTED":
                    await db.update_lead_status(phone, "DO_NOT_CALL", notes="Declined website pitch.")
                async def _delayed_hangup() -> None:
                    await asyncio.sleep(4.5)
                    await hub.send_control({"type": "HANGUP_CALL", "call_id": call_id, "outcome": outcome})
                asyncio.create_task(_delayed_hangup())
                return {"status": "hangup_dispatched"}

            return {"status": "unknown_tool"}

        full_instruction = decision.system_instruction + OWNER_ESCALATION_INSTRUCTION
        session = GeminiLiveBridgeSession(
            rotator=rotator,
            system_instruction=full_instruction,
            on_audio_downlink=hub.send_audio,
            on_tool_call=handle_gemini_tool,
            on_transcript=handle_live_transcript,
        )
        hub.live_session = session
        try:
            await session.start()
            hub.last_error = None
            await rule_engine.consume_rule_if_used(decision.rule_id)
            await hub.send_control(
                {
                    "type": "SESSION_READY",
                    "call_id": call_id,
                    "mode": decision.mode,
                    "lead_name": decision.lead_name,
                    "phone_number": phone,
                }
            )
            # Trigger immediate AI voice greeting so the AI speaks first on connect
            await session.inject_system_directive(INITIAL_GREETING_DIRECTIVE)
            hub.last_event = f"LIVE_AI_ACTIVE:{call_id}"
        except Exception as exc:
            hub.last_error = f"Gemini Live start failed: {exc}"
            logger.error("Gemini Live start failed: %s", exc)
            await handle_live_transcript("AI", f"[Gemini Live Error] {exc}")
        return

    if msg_type == "CALL_ENDED":
        await _finalize_active_call_if_any()
        return


async def _finalize_active_call_if_any() -> None:
    hub.cancel_takeover_timer()
    call = hub.active_call
    session = hub.live_session
    hub.active_call = None
    hub.live_session = None

    if session is not None:
        await session.close()

    if call is not None:
        duration_sec = max(1, int(time.time() - call["started_at"]))
        tx = session.transcript if session else None
        report = await analyzer.analyze_and_store(
            call_id=call["call_id"],
            lead_name=call["lead_name"],
            phone_number=call["phone_number"],
            direction=call["direction"],
            channel=call["channel"],
            duration_sec=duration_sec,
            user_turns=tx.user_turns if tx else [],
            ai_turns=tx.ai_turns if tx else [],
            tool_events=tx.tool_events if tx else [],
        )
        logger.info("Post-call report generated for Call #%s -> %s", report["call_id"], report["outcome"])
        await hub.send_control({"type": "CALL_REPORT_READY", "call_id": report["call_id"], "outcome": report["outcome"]})
