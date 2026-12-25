"""
Browser MCP Add-on: Post-Call Report Card Reader
Polls `/api/reports` from the Cloud Calling Engine and returns formatted
Blueprint-4 Markdown Post-Call Report Cards directly into Gemini / Claude / ChatGPT.
"""

from __future__ import annotations

import os
from typing import Any, Dict, List, Optional

import httpx
from dotenv import load_dotenv
from mcp.server.fastmcp import FastMCP

load_dotenv()

CLOUD_SERVER_URL = os.getenv("CLOUD_SERVER_URL", "http://localhost:8000").rstrip("/")
CLOUD_AUTH_TOKEN = os.getenv("CLOUD_AUTH_TOKEN", "").strip()

mcp = FastMCP("ai-calling-report-reader")


def _auth_headers() -> Dict[str, str]:
    if not CLOUD_AUTH_TOKEN:
        raise RuntimeError("CLOUD_AUTH_TOKEN environment variable is required.")
    return {"Authorization": f"Bearer {CLOUD_AUTH_TOKEN}"}


@mcp.tool()
async def get_latest_call_reports(limit: int = 5) -> Dict[str, Any]:
    """
    Retrieve the latest post-call reports from the Cloud Engine and return both
    structured metadata and rendered Markdown Report Cards for chat display.
    """
    safe_limit = max(1, min(limit, 50))
    async with httpx.AsyncClient(timeout=15.0) as client:
        resp = await client.get(
            f"{CLOUD_SERVER_URL}/api/reports",
            params={"limit": safe_limit},
            headers=_auth_headers(),
        )
        if resp.status_code >= 400:
            return {"ok": False, "status_code": resp.status_code, "error": resp.text}
        data = resp.json()

    reports: List[Dict[str, Any]] = data.get("reports", [])
    markdown_cards = [
        str(r.get("markdown_card") or "").strip()
        for r in reports
        if r.get("markdown_card")
    ]
    return {
        "ok": True,
        "count": len(reports),
        "combined_markdown": "\n\n".join(markdown_cards) if markdown_cards else "No call reports recorded yet.",
        "reports": reports,
    }


@mcp.tool()
async def fetch_call_report(call_id: Optional[str] = None) -> Dict[str, Any]:
    """
    Fetch a specific post-call report by `call_id` (or the most recent report if omitted).
    """
    async with httpx.AsyncClient(timeout=15.0) as client:
        resp = await client.get(
            f"{CLOUD_SERVER_URL}/api/reports",
            params={"limit": 25},
            headers=_auth_headers(),
        )
        if resp.status_code >= 400:
            return {"ok": False, "status_code": resp.status_code, "error": resp.text}
        reports: List[Dict[str, Any]] = resp.json().get("reports", [])

    if not reports:
        return {"ok": False, "error": "No call reports found."}

    if call_id:
        target = call_id.strip().upper()
        for rep in reports:
            if str(rep.get("call_id", "")).upper() == target:
                return {"ok": True, "report": rep, "markdown_card": rep.get("markdown_card", "")}
        return {"ok": False, "error": f"Call report #{target} not found in recent 25 calls."}

    latest = reports[0]
    return {"ok": True, "report": latest, "markdown_card": latest.get("markdown_card", "")}


if __name__ == "__main__":
    mcp.run(transport="stdio")
