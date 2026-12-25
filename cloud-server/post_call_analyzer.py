"""
Post-Call Analyzer & Instant MCP Report Card Generator (Module 3.4).
Triggered immediately (<2s) upon call disconnect:
- Aggregates full transcript, duration, phone number, direction, and tool events.
- Runs structured extraction via Gemini Flash (with deterministic fallback if offline).
- Outputs JSON + Markdown Post-Call Report Card aligned with Blueprint 4.
"""

from __future__ import annotations

import json
import logging
import os
import re
from datetime import datetime, timezone
from typing import Any, Dict, List, Optional

import httpx

from database import Database
from gemini_rotator import GeminiKeyRotator

logger = logging.getLogger("post_call_analyzer")

GEMINI_REST_GENERATE = (
    "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
)


def format_duration(seconds: int) -> str:
    mins, secs = divmod(max(0, int(seconds)), 60)
    return f"{mins:02d}:{secs:02d} mins"


def render_report_card_markdown(report: Dict[str, Any]) -> str:
    outcome = report.get("outcome", "COMPLETED")
    badge = {
        "INTERESTED (YES)": "INTERESTED (YES) -> Saved to Google Contacts",
        "NOT_INTERESTED (NO)": "NOT INTERESTED (NO) -> Marked Do Not Call",
        "CALLBACK_SCHEDULED": "CALLBACK SCHEDULED -> Auto-Cron Set",
        "EXCUSE_DELIVERED": "EXCUSE DELIVERED -> Rule Count Updated",
        "REMINDER_DELIVERED": "REMINDER DELIVERED -> Completed",
    }.get(outcome, outcome)

    return (
        f"### {report.get('direction', 'OUTBOUND')} CALL SUMMARY • Call #{report.get('call_id')}\n"
        f"- **Lead / Contact:** {report.get('lead_name', 'Unknown')} ({report.get('phone_number', '')})\n"
        f"- **Time & Duration:** {report.get('call_time', '')} • {format_duration(report.get('duration_sec', 0))} • ₹0.00 ({report.get('channel', 'SIM')} Call)\n"
        f"- **Outcome:** {badge}\n"
        f"- **Requirements Summary:** {report.get('requirements_summary') or 'None captured'}\n"
        f"- **Next Action:** {report.get('next_action') or 'No further action required'}\n"
        f"- **AI Self-Improvement (Pitch Effectiveness: {report.get('pitch_score', 0)}%):** "
        f"{report.get('ai_self_improvement') or 'Clear and concise call flow.'}"
    )


class PostCallAnalyzer:
    def __init__(self, db: Database, rotator: GeminiKeyRotator) -> None:
        self.db = db
        self.rotator = rotator
        self.model = os.getenv("GEMINI_ANALYSIS_MODEL", "gemini-2.5-flash-lite")

    async def analyze_and_store(
        self,
        call_id: str,
        lead_name: str,
        phone_number: str,
        direction: str,
        channel: str,
        duration_sec: int,
        user_turns: List[str],
        ai_turns: List[str],
        tool_events: List[Dict[str, Any]],
        call_time: Optional[str] = None,
    ) -> Dict[str, Any]:
        ts = call_time or datetime.now(timezone.utc).isoformat()
        transcript = self._interleave_transcript(user_turns, ai_turns)
        extracted = await self._extract_with_gemini_or_fallback(
            lead_name=lead_name,
            phone_number=phone_number,
            direction=direction,
            duration_sec=duration_sec,
            transcript=transcript,
            tool_events=tool_events,
        )

        report = {
            "call_id": call_id,
            "lead_name": extracted.get("lead_name") or lead_name,
            "phone_number": phone_number,
            "direction": direction.upper(),
            "channel": channel.upper(),
            "call_time": ts,
            "duration_sec": int(duration_sec),
            "outcome": extracted["outcome"],
            "requirements_summary": extracted["requirements_summary"],
            "next_action": extracted["next_action"],
            "pitch_score": int(extracted["pitch_score"]),
            "ai_self_improvement": extracted["ai_self_improvement"],
            "transcript": transcript,
        }
        report["report_markdown"] = render_report_card_markdown(report)
        await self.db.save_call_report(report)
        return report

    @staticmethod
    def _interleave_transcript(user_turns: List[str], ai_turns: List[str]) -> List[Dict[str, str]]:
        merged: List[Dict[str, str]] = []
        max_len = max(len(user_turns), len(ai_turns))
        for i in range(max_len):
            if i < len(ai_turns):
                merged.append({"speaker": "AI", "text": ai_turns[i]})
            if i < len(user_turns):
                merged.append({"speaker": "CALLER", "text": user_turns[i]})
        return merged

    async def _extract_with_gemini_or_fallback(
        self,
        lead_name: str,
        phone_number: str,
        direction: str,
        duration_sec: int,
        transcript: List[Dict[str, str]],
        tool_events: List[Dict[str, Any]],
    ) -> Dict[str, Any]:
        # Deterministic baseline from tool events first
        fallback = self._deterministic_fallback(lead_name, direction, transcript, tool_events)

        if self.rotator.total_keys == 0 or not transcript:
            return fallback

        prompt = (
            "Analyze this voice call transcript and return STRICT JSON only with keys: "
            "lead_name (string), outcome (one of: 'INTERESTED (YES)', 'NOT_INTERESTED (NO)', "
            "'CALLBACK_SCHEDULED', 'EXCUSE_DELIVERED', 'REMINDER_DELIVERED'), "
            "requirements_summary (1-2 concise lines), next_action (string), "
            "pitch_score (integer 0-100), ai_self_improvement (concise critique + prompt refinement).\n"
            f"Direction: {direction} | Duration: {duration_sec}s | Lead: {lead_name} | Phone: {phone_number}\n"
            f"Tool Events: {json.dumps(tool_events, ensure_ascii=False)}\n"
            f"Transcript: {json.dumps(transcript, ensure_ascii=False)}"
        )

        try:
            slot = await self.rotator.acquire_key()
            url = GEMINI_REST_GENERATE.format(model=self.model)
            async with httpx.AsyncClient(timeout=8.0) as client:
                resp = await client.post(
                    url,
                    params={"key": slot.api_key},
                    json={
                        "contents": [{"parts": [{"text": prompt}]}],
                        "generationConfig": {"responseMimeType": "application/json", "temperature": 0.2},
                    },
                )
            if resp.status_code == 429:
                await self.rotator.mark_rate_limited(slot.index, reason="post_call_429")
                return fallback
            if resp.status_code != 200:
                return fallback

            body = resp.json()
            text = body["candidates"][0]["content"]["parts"][0]["text"]
            parsed = json.loads(re.sub(r"^```json|```$", "", text.strip(), flags=re.I | re.M).strip())
            return {
                "lead_name": parsed.get("lead_name") or fallback["lead_name"],
                "outcome": parsed.get("outcome") or fallback["outcome"],
                "requirements_summary": parsed.get("requirements_summary") or fallback["requirements_summary"],
                "next_action": parsed.get("next_action") or fallback["next_action"],
                "pitch_score": max(0, min(100, int(parsed.get("pitch_score", fallback["pitch_score"])))),
                "ai_self_improvement": parsed.get("ai_self_improvement") or fallback["ai_self_improvement"],
            }
        except Exception as exc:
            logger.warning("Gemini post-call extraction fell back to deterministic parser: %s", exc)
            return fallback

    @staticmethod
    def _deterministic_fallback(
        lead_name: str,
        direction: str,
        transcript: List[Dict[str, str]],
        tool_events: List[Dict[str, Any]],
    ) -> Dict[str, Any]:
        outcome = "NOT_INTERESTED (NO)"
        req_summary = "No website requirements stated."
        next_action = "Marked Do Not Call."
        score = 72
        improvement = "Keep the opening value proposition under 8 seconds to maximize engagement."

        for ev in tool_events:
            name = ev.get("name")
            args = ev.get("args") or {}
            if name == "mark_lead_interested":
                outcome = "INTERESTED (YES)"
                lead_name = args.get("business_name") or lead_name
                req_summary = args.get("requirements") or "Interested in custom business website."
                next_action = f"Auto-saved as 'Lead - {lead_name}' in Google Contacts."
                score = 92
                improvement = "Handled pitch smoothly; confirm preferred follow-up channel (WhatsApp/call) before closing."
            elif name == "schedule_callback":
                outcome = "CALLBACK_SCHEDULED"
                cb_time = args.get("callback_time_iso", "requested time")
                req_summary = args.get("reason") or "Caller busy; requested callback."
                next_action = f"Auto-Cron callback scheduled for {cb_time}."
                score = 84
                improvement = "Polite callback handling; confirm exact business name before disconnecting."
            elif name == "end_call":
                raw_out = str(args.get("outcome", "")).upper()
                if "EXCUSE" in raw_out:
                    outcome = "EXCUSE_DELIVERED"
                    req_summary = args.get("summary") or "Delivered realistic excuse rule."
                    next_action = "Excuse counter incremented; rule auto-expires after limit."
                    score = 90
                elif "REMINDER" in raw_out:
                    outcome = "REMINDER_DELIVERED"
                    req_summary = args.get("summary") or "Personal reminder delivered."
                    next_action = "Reminder marked COMPLETED."
                    score = 95

        if direction.upper() == "REMINDER" and outcome == "NOT_INTERESTED (NO)":
            outcome = "REMINDER_DELIVERED"
            next_action = "Personal reminder completed."
            score = 95

        return {
            "lead_name": lead_name,
            "outcome": outcome,
            "requirements_summary": req_summary,
            "next_action": next_action,
            "pitch_score": score,
            "ai_self_improvement": improvement,
        }
