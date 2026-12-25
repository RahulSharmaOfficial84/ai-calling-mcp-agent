"""
Browser MCP Add-on: Outbound Dialer, Smart Contact Rules & Reminder Scheduler Tools
Exposes FastMCP tools that orchestrate the Cloud Calling Engine over authenticated REST.
"""

from __future__ import annotations

import os
from typing import Any, Dict, Optional

import httpx
from dotenv import load_dotenv
from mcp.server.fastmcp import FastMCP

load_dotenv()

CLOUD_SERVER_URL = os.getenv("CLOUD_SERVER_URL", "http://localhost:8000").rstrip("/")
CLOUD_AUTH_TOKEN = os.getenv("CLOUD_AUTH_TOKEN", "").strip()

mcp = FastMCP("ai-calling-dialer-bridge")


def _auth_headers() -> Dict[str, str]:
    if not CLOUD_AUTH_TOKEN:
        raise RuntimeError("CLOUD_AUTH_TOKEN environment variable is required.")
    return {"Authorization": f"Bearer {CLOUD_AUTH_TOKEN}"}


@mcp.tool()
async def dispatch_call_campaign(
    filter_tag: str = "default",
    channel: str = "SIM",
    limit: int = 5,
) -> Dict[str, Any]:
    """
    Dispatch pending scraped leads matching `filter_tag` to the Android Companion App
    for outbound AI calling over SIM or WHATSAPP.
    """
    payload = {
        "filter_tag": filter_tag,
        "channel": channel.upper(),
        "limit": max(1, min(limit, 50)),
    }
    async with httpx.AsyncClient(timeout=15.0) as client:
        resp = await client.post(
            f"{CLOUD_SERVER_URL}/api/campaigns/dispatch",
            json=payload,
            headers=_auth_headers(),
        )
        if resp.status_code >= 400:
            return {"ok": False, "status_code": resp.status_code, "error": resp.text}
        return resp.json()


@mcp.tool()
async def set_contact_rule(
    target_name: str,
    phone_number: str,
    excuse_prompt: str,
    max_call_count: int = 1,
    expires_in_days: int = 3,
    expires_at_iso: Optional[str] = None,
) -> Dict[str, Any]:
    """
    Configure Rule 03 (Custom Conditional Excuse Rule) for a specific caller.
    Enforces realistic, professional excuse policy (e.g. in a meeting / driving),
    a strict `max_call_count` cap, and automatic expiry.
    """
    payload: Dict[str, Any] = {
        "target_name": target_name,
        "phone_number": phone_number,
        "excuse_prompt": excuse_prompt,
        "max_call_count": max(1, min(max_call_count, 10)),
        "expires_in_days": max(1, min(expires_in_days, 30)),
    }
    if expires_at_iso:
        payload["expires_at_iso"] = expires_at_iso

    async with httpx.AsyncClient(timeout=15.0) as client:
        resp = await client.post(
            f"{CLOUD_SERVER_URL}/api/rules",
            json=payload,
            headers=_auth_headers(),
        )
        if resp.status_code >= 400:
            return {"ok": False, "status_code": resp.status_code, "error": resp.text}
        return resp.json()


@mcp.tool()
async def list_active_contact_rules() -> Dict[str, Any]:
    """List all currently active custom contact rules in the Cloud Engine."""
    async with httpx.AsyncClient(timeout=15.0) as client:
        resp = await client.get(f"{CLOUD_SERVER_URL}/api/rules", headers=_auth_headers())
        if resp.status_code >= 400:
            return {"ok": False, "status_code": resp.status_code, "error": resp.text}
        return resp.json()


@mcp.tool()
async def set_reminder_call(
    trigger_time_iso: str,
    reminder_message: str,
    target_number: Optional[str] = None,
    channel: str = "SIM",
) -> Dict[str, Any]:
    """
    Configure Rule 04 (Personal Time-Triggered Reminder Call).
    At `trigger_time_iso` (ISO-8601), the Cloud Engine instructs the Android Bridge
    to dial `target_number` (or `USER_SECONDARY_NUMBER`) and speak `reminder_message`.
    """
    payload: Dict[str, Any] = {
        "trigger_time_iso": trigger_time_iso,
        "reminder_message": reminder_message,
        "channel": channel.upper(),
    }
    if target_number:
        payload["target_number"] = target_number

    async with httpx.AsyncClient(timeout=15.0) as client:
        resp = await client.post(
            f"{CLOUD_SERVER_URL}/api/reminders",
            json=payload,
            headers=_auth_headers(),
        )
        if resp.status_code >= 400:
            return {"ok": False, "status_code": resp.status_code, "error": resp.text}
        return resp.json()


@mcp.tool()
async def check_bridge_health() -> Dict[str, Any]:
    """Check Cloud Engine health, Android Bridge WebSocket status, and Gemini API key pool."""
    async with httpx.AsyncClient(timeout=10.0) as client:
        resp = await client.get(f"{CLOUD_SERVER_URL}/health")
        if resp.status_code >= 400:
            return {"ok": False, "status_code": resp.status_code, "error": resp.text}
        return resp.json()


if __name__ == "__main__":
    mcp.run(transport="stdio")
