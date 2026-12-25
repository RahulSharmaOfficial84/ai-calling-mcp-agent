"""
Smart Contact Rule Engine (Module 3.2).
Enforces deterministic 4-tier routing hierarchy:
  RULE 01: Saved contacts safeguard (IGNORE unless active custom rule exists)
  RULE 02: Scraped / unsaved leads (AUTO_HANDLE)
  RULE 03: Custom conditional excuse rule (max_call_count cap + expires_at expiry + realistic policy)
  RULE 04: Personal reminder cron calls
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any, Dict, Optional

from database import Database, normalize_phone


# Reject absurd/unrealistic excuse stories per Module 3.1 / Blueprint 4 policy
FORBIDDEN_EXCUSE_PATTERNS = [
    re.compile(r"\b(alien|ufo|kidnap|died|death|funeral|hospital\s*icu|accident|arrested|jail|police\s*custody|coma)\b", re.I),
]


@dataclass
class CallRoutingDecision:
    action: str  # IGNORE | AUTO_HANDLE
    mode: str    # NONE | OUTBOUND_PITCH | INBOUND_LEAD | CUSTOM_EXCUSE | PERSONAL_REMINDER
    reason: str
    phone_number: str
    lead_name: str = "Unknown"
    rule_id: Optional[int] = None
    excuse_prompt: Optional[str] = None
    system_instruction: str = ""

    def to_dict(self) -> Dict[str, Any]:
        return {
            "action": self.action,
            "mode": self.mode,
            "reason": self.reason,
            "phone_number": self.phone_number,
            "lead_name": self.lead_name,
            "rule_id": self.rule_id,
            "excuse_prompt": self.excuse_prompt,
        }


class RuleEngine:
    def __init__(self, db: Database) -> None:
        self.db = db

    @staticmethod
    def validate_excuse_policy(excuse_prompt: str) -> str:
        clean = (excuse_prompt or "").strip()
        if not clean:
            raise ValueError("Excuse prompt cannot be empty.")
        for pat in FORBIDDEN_EXCUSE_PATTERNS:
            if pat.search(clean):
                raise ValueError(
                    "Policy violation: Only realistic, professional excuses (e.g., in a meeting, driving, busy with work) are permitted."
                )
        return clean

    async def set_excuse_rule(
        self,
        target_name: str,
        phone_number: str,
        excuse_prompt: str,
        max_call_count: int = 1,
        expires_in_days: int = 3,
        expires_at_iso: Optional[str] = None,
    ) -> Dict[str, Any]:
        validated_excuse = self.validate_excuse_policy(excuse_prompt)
        if expires_at_iso:
            expires_dt = datetime.fromisoformat(expires_at_iso.replace("Z", "+00:00"))
            if expires_dt.tzinfo is None:
                expires_dt = expires_dt.replace(tzinfo=timezone.utc)
            expires_at = expires_dt.astimezone(timezone.utc).isoformat()
        else:
            expires_at = (datetime.now(timezone.utc) + timedelta(days=max(1, expires_in_days))).isoformat()

        return await self.db.create_contact_rule(
            target_name=target_name,
            phone_number=phone_number,
            excuse_prompt=validated_excuse,
            max_call_count=max_call_count,
            expires_at=expires_at,
        )

    async def evaluate_call(
        self,
        phone_number: str,
        is_saved_in_contacts: bool,
        direction: str = "INBOUND",
        caller_name: str = "",
        reminder_message: Optional[str] = None,
    ) -> CallRoutingDecision:
        """
        Deterministic routing evaluation in exact specification order:
          0. RULE 04 (Explicit personal reminder outbound trigger)
          1. RULE 03 (Active non-expired custom excuse rule overrides saved-contact ignore)
          2. RULE 01 (Saved contact safeguard -> IGNORE)
          3. RULE 02 (Scraped lead or unsaved prospect -> AUTO_HANDLE)
        """
        norm = normalize_phone(phone_number)
        if not norm:
            return CallRoutingDecision(
                action="IGNORE",
                mode="NONE",
                reason="Invalid or empty phone number",
                phone_number="",
            )

        # RULE 04: Personal reminder call to user's secondary number
        if direction.upper() == "REMINDER" and reminder_message:
            return CallRoutingDecision(
                action="AUTO_HANDLE",
                mode="PERSONAL_REMINDER",
                reason="Rule 04: Scheduled personal reminder call",
                phone_number=norm,
                lead_name=caller_name or "Owner Reminder",
                system_instruction=self.build_system_instruction(
                    mode="PERSONAL_REMINDER",
                    lead_name=caller_name or "Sir",
                    reminder_message=reminder_message,
                ),
            )

        # Purge expired rules before evaluation
        await self.db.purge_expired_rules()

        # Check RULE 03: Active Custom Conditional Excuse Rule
        rule = await self.db.get_active_rule_for_phone(norm)
        if rule is not None:
            now_utc = datetime.now(timezone.utc)
            exp_dt = datetime.fromisoformat(rule["expires_at"].replace("Z", "+00:00"))
            if exp_dt.tzinfo is None:
                exp_dt = exp_dt.replace(tzinfo=timezone.utc)

            if rule["current_call_count"] >= rule["max_call_count"] or now_utc >= exp_dt:
                await self.db.deactivate_rule(rule["id"])
            else:
                return CallRoutingDecision(
                    action="AUTO_HANDLE",
                    mode="CUSTOM_EXCUSE",
                    reason=f"Rule 03: Active custom excuse rule #{rule['id']} ({rule['current_call_count'] + 1}/{rule['max_call_count']})",
                    phone_number=norm,
                    lead_name=rule["target_name"] or caller_name or "Caller",
                    rule_id=rule["id"],
                    excuse_prompt=rule["excuse_prompt"],
                    system_instruction=self.build_system_instruction(
                        mode="CUSTOM_EXCUSE",
                        lead_name=rule["target_name"] or caller_name or "Sir",
                        excuse_prompt=rule["excuse_prompt"],
                    ),
                )

        # RULE 01: Default Saved Contacts Safeguard (protects personal INBOUND calls)
        if is_saved_in_contacts and direction.upper() != "OUTBOUND":
            return CallRoutingDecision(
                action="IGNORE",
                mode="NONE",
                reason="Rule 01: Saved contact with no active custom rule — user handles personal call.",
                phone_number=norm,
                lead_name=caller_name or "Saved Contact",
            )

        # RULE 02: Scraped Leads OR Unsaved New Prospects
        lead = await self.db.find_lead_by_phone(norm)
        if lead and lead.get("status") == "DO_NOT_CALL" and direction.upper() == "OUTBOUND":
            return CallRoutingDecision(
                action="IGNORE",
                mode="NONE",
                reason="Lead marked DO_NOT_CALL from previous conversation.",
                phone_number=norm,
                lead_name=lead.get("business_name", "Lead"),
            )

        lead_name = (lead.get("business_name") if lead else "") or caller_name or "Business Owner"
        mode = "OUTBOUND_PITCH" if direction.upper() == "OUTBOUND" else "INBOUND_LEAD"
        reason = (
            f"Rule 02: Matched scraped lead '{lead_name}'"
            if lead
            else "Rule 02: Unsaved caller — auto-handling as new prospect"
        )
        return CallRoutingDecision(
            action="AUTO_HANDLE",
            mode=mode,
            reason=reason,
            phone_number=norm,
            lead_name=lead_name,
            system_instruction=self.build_system_instruction(mode=mode, lead_name=lead_name),
        )

    async def consume_rule_if_used(self, rule_id: Optional[int]) -> Optional[Dict[str, Any]]:
        if rule_id is None:
            return None
        return await self.db.increment_rule_usage(rule_id)

    @staticmethod
    def build_system_instruction(
        mode: str,
        lead_name: str = "Sir",
        excuse_prompt: Optional[str] = None,
        reminder_message: Optional[str] = None,
    ) -> str:
        if mode == "CUSTOM_EXCUSE":
            return (
                f"You are a polite, realistic personal voice assistant answering a call from {lead_name}. "
                f"Speak natural, calm Hindi/Hinglish matching the caller's language. "
                f"Deliver ONLY this realistic, professional excuse: \"{excuse_prompt}\". "
                "STRICT POLICY: Never invent fake emergencies, dramatic stories, or unrealistic claims. "
                "Deliver the excuse warmly, then STAY ON THE LINE and wait for the caller to respond. Answer any follow-up questions politely or note any message they want to leave. NEVER call `end_call` in your first turn — ONLY call `end_call` AFTER the caller says okay, bye, or finishes speaking."
            )

        if mode == "PERSONAL_REMINDER":
            return (
                "You are the user's personal reminder calling agent calling their secondary number. "
                "Speak clearly, warmly, and concisely in Hindi/Hinglish. "
                f"Deliver this exact reminder: \"{reminder_message}\". "
                "Once the user acknowledges the reminder, wish them well and call `end_call` immediately."
            )

        # Mode A: Outbound Business Pitch or Inbound New Lead
        return (
            f"You are a polite, natural, human-sounding voice assistant calling {lead_name} on behalf of an independent web developer. "
            "Speak concise, respectful Hindi/Hinglish (match the caller's language). Keep every turn short (1-2 sentences) for <1s conversational flow. "
            "Pitch custom website development to help grow their business online.\n"
            "Follow these 3 strict branches:\n"
            "1. YES / INTERESTED: Politely ask for their business type and key website requirements (e.g., e-commerce, WhatsApp order link, booking, catalog). "
            "Explicitly state that pricing and cost will be discussed directly later by the developer. Call `mark_lead_interested` with their business name and requirements.\n"
            "2. NO / NOT INTERESTED: Say 'Okay sir, thank you aapka keemti time dene ke liye' and immediately trigger the `end_call` tool with outcome='NOT_INTERESTED'.\n"
            "3. CALL LATER / BUSY: Politely ask: 'Sir, kal ya kis exact time par call karun taaki aapko disturb na ho?' "
            "Once they give a date/time, trigger `schedule_callback` with the ISO timestamp and then politely end the call."
        )
