"""
Async SQLite persistence layer (aiosqlite) for ai-calling-mcp-agent.
Stores leads, smart contact excuse rules, scheduled callbacks/reminders,
and structured post-call analysis reports within a <512MB RAM cloud container.
"""

from __future__ import annotations

import json
import os
import re
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from typing import Any, AsyncIterator, Dict, List, Optional

import aiosqlite


DEFAULT_DB_PATH = os.getenv("DB_PATH", "/data/agent_state.db")


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def normalize_phone(phone: str) -> str:
    """Normalize phone numbers to canonical digit/E.164-friendly form for deterministic matching."""
    if not phone:
        return ""
    cleaned = re.sub(r"[^\d+]", "", phone.strip())
    digits = re.sub(r"\D", "", cleaned)
    if len(digits) == 10:
        return f"+91{digits}"
    if cleaned.startswith("+"):
        return f"+{digits}"
    return f"+{digits}" if digits else ""


def phone_suffix_10(phone: str) -> str:
    digits = re.sub(r"\D", "", phone or "")
    return digits[-10:] if len(digits) >= 10 else digits


SCHEMA_SQL = """
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;
PRAGMA foreign_keys=ON;

CREATE TABLE IF NOT EXISTS leads (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    business_name TEXT NOT NULL,
    phone_number TEXT NOT NULL UNIQUE,
    phone_suffix TEXT NOT NULL,
    category TEXT DEFAULT '',
    address TEXT DEFAULT '',
    source TEXT DEFAULT 'google_maps',
    filter_tag TEXT DEFAULT 'default',
    status TEXT NOT NULL DEFAULT 'PENDING', -- PENDING, QUEUED, CALLED, INTERESTED, NOT_INTERESTED, DO_NOT_CALL, CALLBACK_SCHEDULED
    notes TEXT DEFAULT '',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_leads_suffix ON leads(phone_suffix);
CREATE INDEX IF NOT EXISTS idx_leads_status ON leads(status);

CREATE TABLE IF NOT EXISTS contact_rules (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    target_name TEXT NOT NULL,
    phone_number TEXT NOT NULL,
    phone_suffix TEXT NOT NULL,
    excuse_prompt TEXT NOT NULL,
    max_call_count INTEGER NOT NULL DEFAULT 1,
    current_call_count INTEGER NOT NULL DEFAULT 0,
    expires_at TEXT NOT NULL,
    active INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rules_suffix_active ON contact_rules(phone_suffix, active);

CREATE TABLE IF NOT EXISTS scheduled_jobs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    job_type TEXT NOT NULL, -- CALLBACK, PERSONAL_REMINDER
    target_name TEXT DEFAULT '',
    target_number TEXT NOT NULL,
    channel TEXT NOT NULL DEFAULT 'SIM', -- SIM, WHATSAPP
    trigger_time TEXT NOT NULL,
    message_prompt TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING', -- PENDING, DISPATCHED, COMPLETED, FAILED, CANCELLED
    created_at TEXT NOT NULL,
    executed_at TEXT
);

CREATE INDEX IF NOT EXISTS idx_jobs_status_time ON scheduled_jobs(status, trigger_time);

CREATE TABLE IF NOT EXISTS call_reports (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    call_id TEXT NOT NULL UNIQUE,
    lead_name TEXT NOT NULL,
    phone_number TEXT NOT NULL,
    direction TEXT NOT NULL, -- OUTBOUND, INBOUND, REMINDER
    channel TEXT NOT NULL DEFAULT 'SIM',
    call_time TEXT NOT NULL,
    duration_sec INTEGER NOT NULL DEFAULT 0,
    outcome TEXT NOT NULL, -- INTERESTED (YES), NOT_INTERESTED (NO), CALLBACK_SCHEDULED, EXCUSE_DELIVERED, REMINDER_DELIVERED
    requirements_summary TEXT DEFAULT '',
    next_action TEXT DEFAULT '',
    pitch_score INTEGER NOT NULL DEFAULT 0,
    ai_self_improvement TEXT DEFAULT '',
    transcript_json TEXT NOT NULL DEFAULT '[]',
    report_markdown TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_reports_created ON call_reports(created_at DESC);
"""


class Database:
    """Lightweight async SQLite repository with WAL mode and strict connection hygiene."""

    def __init__(self, db_path: Optional[str] = None) -> None:
        self.db_path = db_path or DEFAULT_DB_PATH

    async def init(self) -> None:
        parent = os.path.dirname(os.path.abspath(self.db_path))
        if parent:
            os.makedirs(parent, exist_ok=True)
        async with self.connect() as conn:
            await conn.executescript(SCHEMA_SQL)
            await conn.commit()

    @asynccontextmanager
    async def connect(self) -> AsyncIterator[aiosqlite.Connection]:
        conn = await aiosqlite.connect(self.db_path, timeout=15.0)
        conn.row_factory = aiosqlite.Row
        try:
            yield conn
        finally:
            await conn.close()

    # ------------------------------------------------------------------
    # LEADS CRUD
    # ------------------------------------------------------------------
    async def upsert_leads(self, leads: List[Dict[str, Any]], filter_tag: str = "default") -> int:
        now = utc_now_iso()
        inserted = 0
        async with self.connect() as conn:
            for item in leads:
                phone = normalize_phone(str(item.get("phone") or item.get("phone_number") or ""))
                if not phone:
                    continue
                suffix = phone_suffix_10(phone)
                name = str(item.get("name") or item.get("business_name") or "Unknown Business").strip()[:120]
                category = str(item.get("category") or "").strip()[:80]
                address = str(item.get("address") or "").strip()[:200]
                tag = str(item.get("filter_tag") or filter_tag).strip()[:64]
                await conn.execute(
                    """
                    INSERT INTO leads (business_name, phone_number, phone_suffix, category, address, filter_tag, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)
                    ON CONFLICT(phone_number) DO UPDATE SET
                        business_name=excluded.business_name,
                        category=excluded.category,
                        address=excluded.address,
                        filter_tag=excluded.filter_tag,
                        updated_at=excluded.updated_at
                    """,
                    (name, phone, suffix, category, address, tag, now, now),
                )
                inserted += 1
            await conn.commit()
        return inserted

    async def find_lead_by_phone(self, phone: str) -> Optional[Dict[str, Any]]:
        suffix = phone_suffix_10(phone)
        if not suffix:
            return None
        async with self.connect() as conn:
            cur = await conn.execute(
                "SELECT * FROM leads WHERE phone_suffix = ? ORDER BY id DESC LIMIT 1",
                (suffix,),
            )
            row = await cur.fetchone()
            return dict(row) if row else None

    async def get_pending_leads(self, filter_tag: Optional[str] = None, limit: int = 20) -> List[Dict[str, Any]]:
        async with self.connect() as conn:
            if filter_tag and filter_tag != "all":
                cur = await conn.execute(
                    "SELECT * FROM leads WHERE status = 'PENDING' AND filter_tag = ? ORDER BY id ASC LIMIT ?",
                    (filter_tag, limit),
                )
            else:
                cur = await conn.execute(
                    "SELECT * FROM leads WHERE status = 'PENDING' ORDER BY id ASC LIMIT ?",
                    (limit,),
                )
            rows = await cur.fetchall()
            return [dict(r) for r in rows]

    async def update_lead_status(self, phone: str, status: str, notes: Optional[str] = None) -> None:
        suffix = phone_suffix_10(phone)
        if not suffix:
            return
        now = utc_now_iso()
        async with self.connect() as conn:
            if notes is not None:
                await conn.execute(
                    "UPDATE leads SET status = ?, notes = ?, updated_at = ? WHERE phone_suffix = ?",
                    (status, notes[:1000], now, suffix),
                )
            else:
                await conn.execute(
                    "UPDATE leads SET status = ?, updated_at = ? WHERE phone_suffix = ?",
                    (status, now, suffix),
                )
            await conn.commit()

    # ------------------------------------------------------------------
    # CONTACT RULES CRUD (RULE 03)
    # ------------------------------------------------------------------
    async def create_contact_rule(
        self,
        target_name: str,
        phone_number: str,
        excuse_prompt: str,
        max_call_count: int,
        expires_at: str,
    ) -> Dict[str, Any]:
        norm = normalize_phone(phone_number)
        suffix = phone_suffix_10(norm)
        now = utc_now_iso()
        async with self.connect() as conn:
            # Deactivate older rules for same number to prevent conflicts
            await conn.execute(
                "UPDATE contact_rules SET active = 0 WHERE phone_suffix = ? AND active = 1",
                (suffix,),
            )
            cur = await conn.execute(
                """
                INSERT INTO contact_rules
                    (target_name, phone_number, phone_suffix, excuse_prompt, max_call_count, current_call_count, expires_at, active, created_at)
                VALUES (?, ?, ?, ?, ?, 0, ?, 1, ?)
                """,
                (target_name.strip(), norm, suffix, excuse_prompt.strip(), max(1, max_call_count), expires_at, now),
            )
            await conn.commit()
            rule_id = cur.lastrowid
            cur2 = await conn.execute("SELECT * FROM contact_rules WHERE id = ?", (rule_id,))
            row = await cur2.fetchone()
            return dict(row)

    async def get_active_rule_for_phone(self, phone_number: str) -> Optional[Dict[str, Any]]:
        suffix = phone_suffix_10(phone_number)
        if not suffix:
            return None
        async with self.connect() as conn:
            cur = await conn.execute(
                "SELECT * FROM contact_rules WHERE phone_suffix = ? AND active = 1 ORDER BY id DESC LIMIT 1",
                (suffix,),
            )
            row = await cur.fetchone()
            return dict(row) if row else None

    async def increment_rule_usage(self, rule_id: int) -> Optional[Dict[str, Any]]:
        async with self.connect() as conn:
            await conn.execute(
                "UPDATE contact_rules SET current_call_count = current_call_count + 1 WHERE id = ?",
                (rule_id,),
            )
            await conn.execute(
                "UPDATE contact_rules SET active = 0 WHERE id = ? AND current_call_count >= max_call_count",
                (rule_id,),
            )
            await conn.commit()
            cur = await conn.execute("SELECT * FROM contact_rules WHERE id = ?", (rule_id,))
            row = await cur.fetchone()
            return dict(row) if row else None

    async def deactivate_rule(self, rule_id: int) -> None:
        async with self.connect() as conn:
            await conn.execute("UPDATE contact_rules SET active = 0 WHERE id = ?", (rule_id,))
            await conn.commit()

    async def purge_expired_rules(self) -> int:
        now = utc_now_iso()
        async with self.connect() as conn:
            cur = await conn.execute(
                "UPDATE contact_rules SET active = 0 WHERE active = 1 AND (expires_at <= ? OR current_call_count >= max_call_count)",
                (now,),
            )
            await conn.commit()
            return cur.rowcount or 0

    async def list_active_rules(self) -> List[Dict[str, Any]]:
        await self.purge_expired_rules()
        async with self.connect() as conn:
            cur = await conn.execute("SELECT * FROM contact_rules WHERE active = 1 ORDER BY id DESC")
            return [dict(r) for r in await cur.fetchall()]

    # ------------------------------------------------------------------
    # SCHEDULED JOBS CRUD (RULE 04 + CALLBACKS)
    # ------------------------------------------------------------------
    async def create_scheduled_job(
        self,
        job_type: str,
        target_number: str,
        trigger_time: str,
        message_prompt: str,
        target_name: str = "",
        channel: str = "SIM",
    ) -> Dict[str, Any]:
        norm = normalize_phone(target_number)
        now = utc_now_iso()
        async with self.connect() as conn:
            cur = await conn.execute(
                """
                INSERT INTO scheduled_jobs
                    (job_type, target_name, target_number, channel, trigger_time, message_prompt, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?)
                """,
                (job_type, target_name.strip(), norm, channel.upper(), trigger_time, message_prompt.strip(), now),
            )
            await conn.commit()
            job_id = cur.lastrowid
            cur2 = await conn.execute("SELECT * FROM scheduled_jobs WHERE id = ?", (job_id,))
            return dict(await cur2.fetchone())

    async def list_pending_jobs(self) -> List[Dict[str, Any]]:
        async with self.connect() as conn:
            cur = await conn.execute(
                "SELECT * FROM scheduled_jobs WHERE status = 'PENDING' ORDER BY trigger_time ASC"
            )
            return [dict(r) for r in await cur.fetchall()]

    async def mark_job_status(self, job_id: int, status: str) -> None:
        now = utc_now_iso()
        async with self.connect() as conn:
            await conn.execute(
                "UPDATE scheduled_jobs SET status = ?, executed_at = ? WHERE id = ?",
                (status, now, job_id),
            )
            await conn.commit()

    # ------------------------------------------------------------------
    # CALL REPORTS CRUD
    # ------------------------------------------------------------------
    async def save_call_report(self, report: Dict[str, Any]) -> Dict[str, Any]:
        now = utc_now_iso()
        transcript_str = json.dumps(report.get("transcript", []), ensure_ascii=False)
        async with self.connect() as conn:
            await conn.execute(
                """
                INSERT INTO call_reports
                    (call_id, lead_name, phone_number, direction, channel, call_time, duration_sec,
                     outcome, requirements_summary, next_action, pitch_score, ai_self_improvement,
                     transcript_json, report_markdown, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(call_id) DO UPDATE SET
                    outcome=excluded.outcome,
                    requirements_summary=excluded.requirements_summary,
                    next_action=excluded.next_action,
                    pitch_score=excluded.pitch_score,
                    ai_self_improvement=excluded.ai_self_improvement,
                    transcript_json=excluded.transcript_json,
                    report_markdown=excluded.report_markdown
                """,
                (
                    report["call_id"],
                    report.get("lead_name", "Unknown"),
                    normalize_phone(report.get("phone_number", "")),
                    report.get("direction", "OUTBOUND"),
                    report.get("channel", "SIM"),
                    report.get("call_time", now),
                    int(report.get("duration_sec", 0)),
                    report.get("outcome", "COMPLETED"),
                    report.get("requirements_summary", ""),
                    report.get("next_action", ""),
                    int(report.get("pitch_score", 0)),
                    report.get("ai_self_improvement", ""),
                    transcript_str,
                    report.get("report_markdown", ""),
                    now,
                ),
            )
            await conn.commit()
        return report

    async def get_recent_reports(self, limit: int = 5) -> List[Dict[str, Any]]:
        async with self.connect() as conn:
            cur = await conn.execute(
                "SELECT * FROM call_reports ORDER BY id DESC LIMIT ?",
                (max(1, min(limit, 50)),),
            )
            rows = [dict(r) for r in await cur.fetchall()]
            for r in rows:
                try:
                    r["transcript"] = json.loads(r.pop("transcript_json", "[]"))
                except Exception:
                    r["transcript"] = []
            return rows
