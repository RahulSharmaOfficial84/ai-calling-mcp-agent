"""
Persistent Async Scheduler (Module 3.2 & 3.4).
Uses APScheduler backed by SQLite `scheduled_jobs` hydration so callbacks
and personal reminder calls execute reliably at exact ISO timestamps across restarts.
"""

from __future__ import annotations

import logging
import os
from datetime import datetime, timezone
from typing import Any, Awaitable, Callable, Dict, Optional

from apscheduler.schedulers.asyncio import AsyncIOScheduler
from apscheduler.triggers.date import DateTrigger
from apscheduler.triggers.interval import IntervalTrigger

from database import Database

logger = logging.getLogger("scheduler")


class CallScheduler:
    def __init__(
        self,
        db: Database,
        dispatch_callback: Callable[[Dict[str, Any]], Awaitable[bool]],
    ) -> None:
        self.db = db
        self.dispatch_callback = dispatch_callback
        self.scheduler = AsyncIOScheduler(timezone=os.getenv("DEFAULT_TIMEZONE", "Asia/Kolkata"))
        self._started = False

    async def start(self) -> None:
        if self._started:
            return
        self.scheduler.add_job(
            self._purge_expired_rules_job,
            trigger=IntervalTrigger(minutes=30),
            id="purge_expired_contact_rules",
            replace_existing=True,
        )
        self.scheduler.start()
        self._started = True
        await self._hydrate_pending_jobs()

    async def shutdown(self) -> None:
        if self._started:
            self.scheduler.shutdown(wait=False)
            self._started = False

    async def _purge_expired_rules_job(self) -> None:
        purged = await self.db.purge_expired_rules()
        if purged > 0:
            logger.info("Purged %d expired/exhausted contact excuse rule(s).", purged)

    async def _hydrate_pending_jobs(self) -> None:
        pending = await self.db.list_pending_jobs()
        for job in pending:
            self._register_apscheduler_job(job)
        logger.info("Hydrated %d pending scheduled job(s) from SQLite.", len(pending))

    def _register_apscheduler_job(self, job: Dict[str, Any]) -> None:
        job_id = int(job["id"])
        run_dt = datetime.fromisoformat(str(job["trigger_time"]).replace("Z", "+00:00"))
        if run_dt.tzinfo is None:
            run_dt = run_dt.replace(tzinfo=timezone.utc)

        now = datetime.now(timezone.utc)
        if run_dt < now:
            run_dt = now

        self.scheduler.add_job(
            self._execute_scheduled_job,
            trigger=DateTrigger(run_date=run_dt),
            args=[job],
            id=f"call_job_{job_id}",
            replace_existing=True,
            misfire_grace_time=300,
        )

    async def _execute_scheduled_job(self, job: Dict[str, Any]) -> None:
        job_id = int(job["id"])
        logger.info("Executing scheduled %s job #%d -> %s", job["job_type"], job_id, job["target_number"])
        try:
            dispatched = await self.dispatch_callback(job)
            await self.db.mark_job_status(job_id, "DISPATCHED" if dispatched else "FAILED")
        except Exception as exc:
            logger.error("Scheduled job #%d failed: %s", job_id, exc)
            await self.db.mark_job_status(job_id, "FAILED")

    async def schedule_callback(
        self,
        target_number: str,
        trigger_time_iso: str,
        lead_name: str = "",
        notes: str = "Scheduled follow-up callback",
        channel: str = "SIM",
    ) -> Dict[str, Any]:
        job = await self.db.create_scheduled_job(
            job_type="CALLBACK",
            target_number=target_number,
            target_name=lead_name,
            channel=channel,
            trigger_time=trigger_time_iso,
            message_prompt=notes,
        )
        self._register_apscheduler_job(job)
        await self.db.update_lead_status(target_number, "CALLBACK_SCHEDULED", notes=f"Callback at {trigger_time_iso}")
        return job

    async def schedule_personal_reminder(
        self,
        target_number: str,
        trigger_time_iso: str,
        reminder_message: str,
        channel: str = "SIM",
    ) -> Dict[str, Any]:
        job = await self.db.create_scheduled_job(
            job_type="PERSONAL_REMINDER",
            target_number=target_number,
            target_name="Personal Reminder",
            channel=channel,
            trigger_time=trigger_time_iso,
            message_prompt=reminder_message,
        )
        self._register_apscheduler_job(job)
        return job
