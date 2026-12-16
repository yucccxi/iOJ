from __future__ import annotations

import hashlib
import uuid
from datetime import datetime, timedelta

from . import settings
from .database import Database


def captcha_hash(captcha_id: str, code: str) -> str:
    return hashlib.sha256(f"{captcha_id}:{code}".encode("utf-8")).hexdigest()


def insert_captcha(
    db: Database,
    *,
    purpose: str = "LOGIN",
    code: str = "ABCDE",
    ttl_seconds: int = 120,
    attempts: int = 0,
    consumed_at: datetime | None = None,
    client_ip: str = "127.0.0.1",
) -> str:
    """Insert a challenge with a known answer so positive captcha paths are testable."""
    captcha_id = uuid.uuid4().hex
    now = settings.now_local()
    db.execute(
        """
        INSERT INTO captcha_challenges
            (id, purpose, code_hash, attempts, expires_at, consumed_at, client_ip, created_at)
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
        """,
        (
            captcha_id,
            purpose,
            captcha_hash(captcha_id, code),
            attempts,
            now + timedelta(seconds=ttl_seconds),
            consumed_at,
            client_ip,
            now,
        ),
    )
    return captcha_id


def issue_captcha(api, purpose: str = "LOGIN", *, headers: dict[str, str] | None = None):
    return api.post("/api/v1/captcha", json={"purpose": purpose}, headers=headers)


def captcha_fields(captcha_id: str, code: str = "ABCDE") -> dict[str, str]:
    return {"captchaId": captcha_id, "captchaCode": code}
