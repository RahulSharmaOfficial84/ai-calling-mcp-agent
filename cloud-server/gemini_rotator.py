"""
Multi-Key Gemini Live API Rotator & Bidirectional WebSocket Audio Bridge (Module 3.1).
- Manages 4-5 free-tier Gemini API keys with <100ms (0.1s) failover on HTTP 429 / quota close frames.
- Bridges 16kHz PCM16 mono uplink from Android directly to Gemini Multimodal Live API (`bidiGenerateContent`).
- Streams real-time LEAD & AI text transcripts (<200ms) back to Android Live Call Monitor.
- Supports Owner Takeover (`request_owner_takeover`), mute/pause during human handoff, and farewell/callback directives.
- Downsamples Gemini's 24kHz PCM16 audio output to 16kHz PCM16 in pure Python (zero heavy ML deps, <150MB RAM).
"""

from __future__ import annotations

import array
import asyncio
import base64
import json
import logging
import os
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Awaitable, Callable, Dict, List, Optional

import websockets
from websockets.exceptions import ConnectionClosed

logger = logging.getLogger("gemini_rotator")

GEMINI_LIVE_WS_BASE = (
    "wss://generativelanguage.googleapis.com/ws/"
    "google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent"
)


class KeyStatus(str, Enum):
    ACTIVE = "ACTIVE"
    RATE_LIMITED_429 = "RATE_LIMITED_429"
    EXHAUSTED = "EXHAUSTED"
    ERROR = "ERROR"


@dataclass
class ApiKeySlot:
    index: int
    api_key: str
    status: KeyStatus = KeyStatus.ACTIVE
    cooldown_until: float = 0.0
    error_count: int = 0
    last_used_at: float = 0.0

    @property
    def masked(self) -> str:
        if len(self.api_key) <= 8:
            return "***"
        return f"{self.api_key[:4]}...{self.api_key[-4:]}"


def downsample_24k_to_16k(pcm_24k: bytes) -> bytes:
    """
    Fast, zero-dependency 24kHz -> 16kHz (3:2 ratio) 16-bit signed little-endian mono PCM downsampler.
    Uses linear interpolation to avoid aliasing while keeping memory footprint negligible.
    """
    if len(pcm_24k) < 6:
        return pcm_24k
    samples = array.array("h")
    samples.frombytes(pcm_24k[: len(pcm_24k) - (len(pcm_24k) % 2)])
    n = len(samples)
    out = array.array("h")
    i = 0
    while i + 2 < n:
        out.append(samples[i])
        mid = (samples[i + 1] + samples[i + 2]) >> 1
        out.append(mid)
        i += 3
    return out.tobytes()


class GeminiKeyRotator:
    """Thread/async-safe multi-key pool with 60s 429 cooldown and <100ms failover."""

    def __init__(self, api_keys: Optional[List[str]] = None, cooldown_seconds: float = 60.0) -> None:
        raw_keys = api_keys
        if raw_keys is None:
            env_val = os.getenv("GEMINI_API_KEYS", "")
            raw_keys = [k.strip() for k in env_val.split(",") if k.strip()]
        self.cooldown_seconds = cooldown_seconds
        self._slots: List[ApiKeySlot] = [
            ApiKeySlot(index=i, api_key=k) for i, k in enumerate(raw_keys)
        ]
        self._cursor = 0
        self._lock = asyncio.Lock()

    @property
    def total_keys(self) -> int:
        return len(self._slots)

    def _refresh_cooldowns(self, now: float) -> None:
        for slot in self._slots:
            if slot.status == KeyStatus.RATE_LIMITED_429 and now >= slot.cooldown_until:
                slot.status = KeyStatus.ACTIVE
                slot.cooldown_until = 0.0

    async def acquire_key(self) -> ApiKeySlot:
        async with self._lock:
            if not self._slots:
                raise RuntimeError("No GEMINI_API_KEYS configured in environment.")
            now = time.monotonic()
            self._refresh_cooldowns(now)

            n = len(self._slots)
            for offset in range(n):
                idx = (self._cursor + offset) % n
                slot = self._slots[idx]
                if slot.status == KeyStatus.ACTIVE:
                    slot.last_used_at = now
                    self._cursor = idx
                    return slot

            earliest = min(self._slots, key=lambda s: s.cooldown_until)
            earliest.last_used_at = now
            self._cursor = earliest.index
            return earliest

    async def mark_rate_limited(self, slot_index: int, reason: str = "429") -> ApiKeySlot:
        """Mark current key RATE_LIMITED_429 for 60s and immediately rotate to next healthy key."""
        t0 = time.perf_counter()
        async with self._lock:
            now = time.monotonic()
            if 0 <= slot_index < len(self._slots):
                bad = self._slots[slot_index]
                bad.status = KeyStatus.RATE_LIMITED_429
                bad.cooldown_until = now + self.cooldown_seconds
                bad.error_count += 1
                logger.warning(
                    "Key #%d (%s) rate-limited (%s); 60s cooldown active.",
                    bad.index,
                    bad.masked,
                    reason,
                )
            self._refresh_cooldowns(now)
            n = len(self._slots)
            for offset in range(1, n + 1):
                idx = (slot_index + offset) % n
                candidate = self._slots[idx]
                if candidate.status == KeyStatus.ACTIVE:
                    candidate.last_used_at = now
                    self._cursor = idx
                    elapsed_ms = (time.perf_counter() - t0) * 1000.0
                    logger.info("Rotated to key #%d (%s) in %.2f ms", candidate.index, candidate.masked, elapsed_ms)
                    return candidate
            raise RuntimeError("All Gemini API keys are currently rate-limited or exhausted.")

    async def mark_error(self, slot_index: int, exhausted: bool = False) -> None:
        async with self._lock:
            if 0 <= slot_index < len(self._slots):
                slot = self._slots[slot_index]
                slot.error_count += 1
                slot.status = KeyStatus.EXHAUSTED if exhausted else KeyStatus.ERROR
                slot.cooldown_until = time.monotonic() + (300.0 if exhausted else 15.0)

    def health_snapshot(self) -> List[Dict[str, Any]]:
        now = time.monotonic()
        self._refresh_cooldowns(now)
        return [
            {
                "index": s.index,
                "key": s.masked,
                "status": s.status.value,
                "cooldown_remaining_sec": max(0, int(s.cooldown_until - now)) if s.cooldown_until > now else 0,
                "error_count": s.error_count,
            }
            for s in self._slots
        ]


LIVE_TOOLS_DECLARATION = [
    {
        "functionDeclarations": [
            {
                "name": "mark_lead_interested",
                "description": "Call when the lead says YES / is interested in website development and shares their business type or requirements.",
                "parameters": {
                    "type": "OBJECT",
                    "properties": {
                        "business_name": {"type": "STRING", "description": "Shop, clinic, or person name"},
                        "business_type": {"type": "STRING", "description": "Business category (e.g., Clinic, Showroom, Gym)"},
                        "requirements": {"type": "STRING", "description": "Short 1-2 line summary of website needs"},
                    },
                    "required": ["business_name", "requirements"],
                },
            },
            {
                "name": "schedule_callback",
                "description": "Call when the lead says they are busy or asks to call later at a specific date/time.",
                "parameters": {
                    "type": "OBJECT",
                    "properties": {
                        "callback_time_iso": {"type": "STRING", "description": "Requested callback time in ISO-8601 format with timezone (e.g., 2026-12-26T16:00:00+05:30)"},
                        "reason": {"type": "STRING", "description": "Brief note on why they asked to call later"},
                    },
                    "required": ["callback_time_iso"],
                },
            },
            {
                "name": "request_owner_takeover",
                "description": (
                    "Trigger an immediate full-screen takeover alert on the owner's Android phone "
                    "whenever the lead asks to speak directly with the owner or developer."
                ),
                "parameters": {
                    "type": "OBJECT",
                    "properties": {
                        "reason": {"type": "STRING", "description": "Short reason why the lead wants to speak to the owner/developer"},
                    },
                    "required": ["reason"],
                },
            },
            {
                "name": "end_call",
                "description": "Terminate the active phone call cleanly after saying goodbye.",
                "parameters": {
                    "type": "OBJECT",
                    "properties": {
                        "outcome": {
                            "type": "STRING",
                            "description": "One of: INTERESTED, NOT_INTERESTED, CALLBACK_SCHEDULED, EXCUSE_DELIVERED, REMINDER_DELIVERED, COMPLETED",
                        },
                        "summary": {"type": "STRING", "description": "Short summary of how the call concluded"},
                    },
                    "required": ["outcome"],
                },
            },
        ]
    }
]


@dataclass
class LiveCallTranscript:
    user_turns: List[str] = field(default_factory=list)
    ai_turns: List[str] = field(default_factory=list)
    tool_events: List[Dict[str, Any]] = field(default_factory=list)


class GeminiLiveBridgeSession:
    """
    Maintains a resilient Gemini Live API WebSocket session for a single phone call.
    Automatically fails over to the next API key on 429 / quota close without dropping Android.
    Supports live transcript streaming and owner takeover mute/resume handoffs.
    """

    def __init__(
        self,
        rotator: GeminiKeyRotator,
        system_instruction: str,
        on_audio_downlink: Callable[[bytes], Awaitable[None]],
        on_tool_call: Callable[[str, Dict[str, Any]], Awaitable[Dict[str, Any]]],
        on_transcript: Optional[Callable[[str, str], Awaitable[None]]] = None,
        model: Optional[str] = None,
    ) -> None:
        self.rotator = rotator
        self.system_instruction = system_instruction
        self.on_audio_downlink = on_audio_downlink
        self.on_tool_call = on_tool_call
        self.on_transcript = on_transcript
        self.model = model or os.getenv("GEMINI_LIVE_MODEL", "gemini-2.0-flash-exp")
        self.transcript = LiveCallTranscript()
        self.muted = False

        self._ws: Optional[Any] = None
        self._current_slot: Optional[ApiKeySlot] = None
        self._reader_task: Optional[asyncio.Task] = None
        self._closed = False
        self._connect_lock = asyncio.Lock()

    def set_muted(self, muted: bool) -> None:
        """Pause AI audio & responses while the human owner takes over the call."""
        self.muted = muted
        logger.info("Gemini Live session muted=%s", muted)

    async def start(self) -> None:
        await self._connect_with_failover()

    async def _connect_with_failover(self, max_attempts: Optional[int] = None) -> None:
        async with self._connect_lock:
            if self._closed:
                return
            attempts = max_attempts or max(1, self.rotator.total_keys)
            last_exc: Optional[Exception] = None

            for _ in range(attempts):
                slot = await self.rotator.acquire_key()
                ws_url = f"{GEMINI_LIVE_WS_BASE}?key={slot.api_key}"
                try:
                    ws = await websockets.connect(
                        ws_url,
                        max_size=4 * 1024 * 1024,
                        ping_interval=20,
                        ping_timeout=20,
                        open_timeout=8,
                    )
                    setup_msg = {
                        "setup": {
                            "model": f"models/{self.model}",
                            "generationConfig": {
                                "responseModalities": ["AUDIO"],
                                "speechConfig": {
                                    "voiceConfig": {
                                        "prebuiltVoiceConfig": {"voiceName": "Aoede"}
                                    }
                                },
                            },
                            "inputAudioTranscription": {},
                            "outputAudioTranscription": {},
                            "systemInstruction": {
                                "parts": [{"text": self.system_instruction}]
                            },
                            "tools": LIVE_TOOLS_DECLARATION,
                        }
                    }
                    await ws.send(json.dumps(setup_msg))
                    self._ws = ws
                    self._current_slot = slot
                    if self._reader_task and not self._reader_task.done():
                        self._reader_task.cancel()
                    self._reader_task = asyncio.create_task(self._read_loop(ws, slot))
                    logger.info("Gemini Live session active on key #%d (%s)", slot.index, slot.masked)
                    return
                except Exception as exc:
                    last_exc = exc
                    msg = str(exc).lower()
                    if "429" in msg or "quota" in msg or "resource_exhausted" in msg:
                        await self.rotator.mark_rate_limited(slot.index, reason=str(exc)[:80])
                    else:
                        await self.rotator.mark_error(slot.index, exhausted=False)
            raise RuntimeError(f"Failed to establish Gemini Live session after failover: {last_exc}")

    async def send_pcm16_audio(self, pcm_16k_bytes: bytes) -> None:
        if self._closed or self.muted or not pcm_16k_bytes:
            return
        if self._ws is None:
            await self._connect_with_failover()
        payload = {
            "realtimeInput": {
                "mediaChunks": [
                    {
                        "mimeType": "audio/pcm;rate=16000",
                        "data": base64.b64encode(pcm_16k_bytes).decode("ascii"),
                    }
                ]
            }
        }
        try:
            await self._ws.send(json.dumps(payload))
        except ConnectionClosed as exc:
            if not self._closed:
                await self._handle_disconnect_failover(exc)

    async def send_text_prompt(self, text: str, end_of_turn: bool = True, record_as_lead: bool = True) -> None:
        if self._closed or not text:
            return
        if self._ws is None:
            await self._connect_with_failover()
        if record_as_lead:
            self.transcript.user_turns.append(text)
            await self._emit_transcript("LEAD", text)
        payload = {
            "clientContent": {
                "turns": [{"role": "user", "parts": [{"text": text}]}],
                "turnComplete": end_of_turn,
            }
        }
        await self._ws.send(json.dumps(payload))

    async def inject_system_directive(self, directive: str) -> None:
        """Inject an immediate runtime instruction (e.g., takeover farewell or callback prompt)."""
        await self.send_text_prompt(f"[SYSTEM DIRECTIVE]: {directive}", end_of_turn=True, record_as_lead=False)

    async def _emit_transcript(self, speaker: str, text: str) -> None:
        cleaned = text.strip()
        if not cleaned or self.on_transcript is None:
            return
        try:
            await self.on_transcript(speaker, cleaned)
        except Exception as exc:
            logger.warning("Transcript callback failed: %s", exc)

    async def _handle_disconnect_failover(self, exc: Exception) -> None:
        reason = str(exc)
        if self._current_slot is not None:
            if "429" in reason or "1008" in reason or "quota" in reason.lower() or "exhausted" in reason.lower():
                await self.rotator.mark_rate_limited(self._current_slot.index, reason=reason[:80])
            else:
                await self.rotator.mark_error(self._current_slot.index, exhausted=False)
        self._ws = None
        if not self._closed:
            await self._connect_with_failover()

    async def _read_loop(self, ws: Any, slot: ApiKeySlot) -> None:
        try:
            async for raw in ws:
                if self._closed:
                    break
                data = json.loads(raw) if isinstance(raw, (str, bytes)) else {}

                server_content = data.get("serverContent") or {}
                model_turn = server_content.get("modelTurn") or {}
                for part in model_turn.get("parts") or []:
                    if "text" in part and part["text"].strip():
                        txt = part["text"].strip()
                        self.transcript.ai_turns.append(txt)
                        await self._emit_transcript("AI", txt)
                    inline = part.get("inlineData") or {}
                    if inline.get("data") and str(inline.get("mimeType", "")).startswith("audio/pcm"):
                        if not self.muted:
                            raw_24k = base64.b64decode(inline["data"])
                            pcm_16k = downsample_24k_to_16k(raw_24k)
                            await self.on_audio_downlink(pcm_16k)

                output_tx = server_content.get("outputTranscription") or {}
                if output_tx.get("text"):
                    ai_txt = str(output_tx["text"]).strip()
                    if ai_txt:
                        self.transcript.ai_turns.append(ai_txt)
                        await self._emit_transcript("AI", ai_txt)

                input_tx = server_content.get("inputTranscription") or {}
                if input_tx.get("text"):
                    lead_txt = str(input_tx["text"]).strip()
                    if lead_txt:
                        self.transcript.user_turns.append(lead_txt)
                        await self._emit_transcript("LEAD", lead_txt)

                tool_call = data.get("toolCall") or {}
                func_calls = tool_call.get("functionCalls") or []
                if func_calls:
                    responses = []
                    for fc in func_calls:
                        fn_name = fc.get("name", "")
                        fn_args = fc.get("args") or {}
                        fn_id = fc.get("id", "")
                        self.transcript.tool_events.append({"name": fn_name, "args": fn_args})
                        result = await self.on_tool_call(fn_name, fn_args)
                        responses.append({"id": fn_id, "name": fn_name, "response": result})
                    await ws.send(json.dumps({"toolResponse": {"functionResponses": responses}}))

        except asyncio.CancelledError:
            return
        except ConnectionClosed as exc:
            if not self._closed:
                logger.warning("Gemini Live WS closed on key #%d (%s): %s", slot.index, slot.masked, exc)
                try:
                    await self._handle_disconnect_failover(exc)
                except Exception as fail_exc:
                    logger.error("Gemini Live failover failed: %s", fail_exc)
        except Exception as exc:
            logger.error("Unexpected Gemini Live read error: %s", exc)

    async def close(self) -> None:
        self._closed = True
        if self._reader_task and not self._reader_task.done():
            self._reader_task.cancel()
        if self._ws is not None:
            try:
                await self._ws.close()
            except Exception:
                pass
            self._ws = None
