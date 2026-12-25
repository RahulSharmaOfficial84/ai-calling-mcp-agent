"""
Browser MCP Add-on: Big-Business Google Maps Lead Scraper & Local Queue (`leads.json`)
Strictly filters out small roadside shops and extracts ONLY established, high-potential businesses:
  1. Minimum 30+ Google Reviews AND 4.0+ Star Rating.
  2. NO existing custom website (empty or social-media-only links like Instagram/Facebook).
  3. Active 'Open' status and prioritized high-ticket categories (Clinics/Hospitals, Gyms,
     Showrooms, Coaching Institutes, Hotels, Real Estate, Agencies).
"""

from __future__ import annotations

import json
import os
import re
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlparse

import httpx
from dotenv import load_dotenv
from mcp.server.fastmcp import FastMCP

load_dotenv()

CLOUD_SERVER_URL = os.getenv("CLOUD_SERVER_URL", "http://localhost:8000").rstrip("/")
CLOUD_AUTH_TOKEN = os.getenv("CLOUD_AUTH_TOKEN", "").strip()
LEADS_JSON_PATH = Path(os.getenv("LEADS_JSON_PATH", Path(__file__).resolve().parent / "leads.json"))

MIN_REVIEWS_THRESHOLD = 30
MIN_RATING_THRESHOLD = 4.0

SOCIAL_ONLY_DOMAINS = (
    "instagram.com",
    "facebook.com",
    "fb.com",
    "m.facebook.com",
    "wa.me",
    "whatsapp.com",
    "linktr.ee",
    "youtube.com",
    "youtu.be",
    "justdial.com",
    "indiamart.com",
    "g.page",
    "maps.google.com",
    "business.site",
)

HIGH_TICKET_CATEGORY_KEYWORDS = (
    "clinic",
    "hospital",
    "dental",
    "dentist",
    "healthcare",
    "diagnostic",
    "gym",
    "fitness",
    "showroom",
    "automobile",
    "car dealer",
    "jeweller",
    "jewelry",
    "furniture",
    "coaching",
    "institute",
    "academy",
    "school",
    "college",
    "hotel",
    "resort",
    "banquet",
    "real estate",
    "property",
    "builder",
    "developer",
    "architect",
    "interior",
    "agency",
    "marketing",
    "salon",
    "spa",
)

mcp = FastMCP("ai-calling-maps-lead-scraper")


def normalize_phone(raw: str) -> str:
    """Normalize phone numbers to E.164-like digits with optional leading '+'."""
    if not raw:
        return ""
    cleaned = re.sub(r"[^\d+]", "", raw.strip())
    if cleaned.startswith("00"):
        cleaned = "+" + cleaned[2:]
    elif not cleaned.startswith("+") and len(cleaned) == 10:
        cleaned = "+91" + cleaned
    return cleaned


def _has_custom_website(website: str) -> bool:
    """Returns True if the business already owns a custom domain website."""
    url = website.strip().lower()
    if not url or url in {"none", "n/a", "na", "-", "null"}:
        return False
    if not url.startswith(("http://", "https://")):
        url = "https://" + url
    host = (urlparse(url).netloc or "").lower().lstrip("www.")
    if not host:
        return False
    return not any(host == dom or host.endswith("." + dom) for dom in SOCIAL_ONLY_DOMAINS)


def _is_high_ticket_category(category: str, name: str) -> bool:
    haystack = f"{category} {name}".lower()
    return any(kw in haystack for kw in HIGH_TICKET_CATEGORY_KEYWORDS)


def qualify_big_business_lead(raw_lead: Dict[str, Any]) -> Tuple[bool, str, str]:
    """
    Evaluate whether a scraped Google Maps listing meets the Big-Business Only filter.
    Returns: (is_qualified, reason, priority_tier)
    """
    reviews = int(raw_lead.get("reviews_count") or raw_lead.get("reviews") or 0)
    try:
        rating = float(raw_lead.get("rating") or raw_lead.get("stars") or 0.0)
    except (TypeError, ValueError):
        rating = 0.0

    status_text = str(raw_lead.get("business_status") or raw_lead.get("open_status") or "Open").strip().lower()
    website = str(raw_lead.get("website") or raw_lead.get("website_url") or "").strip()
    category = str(raw_lead.get("category") or "").strip()
    name = str(raw_lead.get("name") or raw_lead.get("business_name") or "").strip()

    if "permanently closed" in status_text or "temporarily closed" in status_text or status_text == "closed":
        return False, f"Business not active ({status_text})", "REJECTED"

    if reviews < MIN_REVIEWS_THRESHOLD:
        return False, f"Too few reviews ({reviews} < {MIN_REVIEWS_THRESHOLD})", "REJECTED"

    if rating < MIN_RATING_THRESHOLD:
        return False, f"Rating below threshold ({rating:.1f} < {MIN_RATING_THRESHOLD:.1f})", "REJECTED"

    if _has_custom_website(website):
        return False, f"Already has custom website ({website})", "REJECTED"

    tier = "HIGH_TICKET" if _is_high_ticket_category(category, name) else "QUALIFIED"
    return True, "Qualified established business without custom website", tier


def _load_local_leads() -> List[Dict[str, Any]]:
    if not LEADS_JSON_PATH.exists():
        return []
    try:
        data = json.loads(LEADS_JSON_PATH.read_text(encoding="utf-8"))
        return data if isinstance(data, list) else []
    except (json.JSONDecodeError, OSError):
        return []


def _write_local_leads(leads: List[Dict[str, Any]]) -> None:
    LEADS_JSON_PATH.parent.mkdir(parents=True, exist_ok=True)
    LEADS_JSON_PATH.write_text(json.dumps(leads, indent=2, ensure_ascii=False), encoding="utf-8")


@mcp.tool()
async def save_scraped_leads(
    leads_list: List[Dict[str, Any]],
    filter_tag: str = "default",
    sync_to_cloud: bool = True,
    big_business_only: bool = True,
) -> Dict[str, Any]:
    """
    Filter and save Google Maps business leads into local `leads.json` and sync to Cloud Engine.

    When `big_business_only=True` (default), strictly enforces:
      - reviews_count >= 30 AND rating >= 4.0
      - NO existing custom website (empty or social media links only)
      - Active Open status, prioritizing high-ticket categories (Clinics, Gyms, Showrooms,
        Coaching Institutes, Hotels, Real Estate, Agencies).
    """
    existing = _load_local_leads()
    by_phone: Dict[str, Dict[str, Any]] = {
        normalize_phone(str(item.get("phone", ""))): item
        for item in existing
        if normalize_phone(str(item.get("phone", "")))
    }

    now_iso = datetime.now(timezone.utc).isoformat()
    qualified_entries: List[Dict[str, Any]] = []
    rejected_summary: List[Dict[str, str]] = []

    for raw_lead in leads_list:
        name = str(raw_lead.get("name") or raw_lead.get("business_name") or "").strip()
        phone = normalize_phone(str(raw_lead.get("phone") or raw_lead.get("phone_number") or ""))
        if not name or not phone:
            rejected_summary.append({"name": name or "Unknown", "reason": "Missing name or phone"})
            continue

        priority_tier = "QUALIFIED"
        if big_business_only:
            ok, reason, priority_tier = qualify_big_business_lead(raw_lead)
            if not ok:
                rejected_summary.append({"name": name, "reason": reason})
                continue

        entry = {
            "name": name,
            "phone": phone,
            "category": str(raw_lead.get("category") or "").strip(),
            "address": str(raw_lead.get("address") or "").strip(),
            "rating": float(raw_lead.get("rating") or raw_lead.get("stars") or 0.0),
            "reviews_count": int(raw_lead.get("reviews_count") or raw_lead.get("reviews") or 0),
            "website": str(raw_lead.get("website") or "").strip(),
            "business_status": str(raw_lead.get("business_status") or "Open").strip(),
            "priority_tier": priority_tier,
            "filter_tag": filter_tag,
            "status": by_phone.get(phone, {}).get("status", "PENDING"),
            "scraped_at": now_iso,
        }
        qualified_entries.append(entry)

    # Prioritize HIGH_TICKET categories and highest review counts first
    qualified_entries.sort(
        key=lambda e: (0 if e["priority_tier"] == "HIGH_TICKET" else 1, -e["reviews_count"], -e["rating"])
    )

    normalized_batch: List[Dict[str, Any]] = []
    for entry in qualified_entries:
        by_phone[entry["phone"]] = entry
        normalized_batch.append(
            {
                "name": entry["name"],
                "phone": entry["phone"],
                "category": entry["category"],
                "address": entry["address"],
                "filter_tag": filter_tag,
            }
        )

    merged = list(by_phone.values())
    _write_local_leads(merged)

    cloud_result: Optional[Dict[str, Any]] = None
    if sync_to_cloud and normalized_batch:
        if not CLOUD_AUTH_TOKEN:
            cloud_result = {"synced": False, "error": "CLOUD_AUTH_TOKEN is not set."}
        else:
            headers = {"Authorization": f"Bearer {CLOUD_AUTH_TOKEN}"}
            payload = {"leads": normalized_batch, "filter_tag": filter_tag}
            async with httpx.AsyncClient(timeout=15.0) as client:
                resp = await client.post(f"{CLOUD_SERVER_URL}/api/leads", json=payload, headers=headers)
                if resp.status_code == 200:
                    cloud_result = {"synced": True, "response": resp.json()}
                else:
                    cloud_result = {"synced": False, "status_code": resp.status_code, "detail": resp.text}

    return {
        "ok": True,
        "big_business_only": big_business_only,
        "saved_local_count": len(normalized_batch),
        "rejected_count": len(rejected_summary),
        "rejected_samples": rejected_summary[:10],
        "total_in_leads_json": len(merged),
        "leads_json_path": str(LEADS_JSON_PATH),
        "filter_tag": filter_tag,
        "cloud_sync": cloud_result,
    }


@mcp.tool()
def list_local_leads(filter_tag: Optional[str] = None, limit: int = 25) -> Dict[str, Any]:
    """Read locally stored qualified leads from `leads.json`, optionally filtered by tag."""
    leads = _load_local_leads()
    if filter_tag:
        leads = [l for l in leads if l.get("filter_tag") == filter_tag]
    return {"ok": True, "count": len(leads), "leads": leads[: max(1, min(limit, 100))]}


if __name__ == "__main__":
    mcp.run(transport="stdio")
