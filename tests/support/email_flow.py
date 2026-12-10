from __future__ import annotations

from datetime import datetime, timedelta

from . import settings
from .captcha import insert_captcha
from .server import Server
from .smtp import FakeSmtp


def send_email_code_raw(
    server: Server,
    email: str,
    *,
    purpose: str = "REGISTER",
    captcha_code: str = "ABCDE",
):
    assert server.db is not None
    captcha_id = insert_captcha(server.db, purpose="EMAIL_SENDING", code=captcha_code)
    path = (
        "/api/v1/auth/email-codes"
        if purpose == "REGISTER"
        else "/api/v1/auth/password-reset-codes"
    )
    return server.api().post(
        path,
        json={
            "email": email,
            "captchaId": captcha_id,
            "captchaCode": captcha_code,
        },
    )


def send_email_code(
    server: Server,
    email: str,
    *,
    purpose: str = "REGISTER",
    smtp: FakeSmtp | None = None,
    captcha_code: str = "ABCDE",
) -> dict:
    data = send_email_code_raw(
        server, email, purpose=purpose, captcha_code=captcha_code
    ).assert_ok()
    if smtp is not None:
        smtp.wait_for_mail(email)
    return data


def clear_email_cooldown(server: Server, email: str) -> None:
    """Move prior sends far enough back that the resend cooldown no longer applies."""
    assert server.db is not None
    server.db.execute(
        """
        UPDATE email_verification_codes
        SET created_at = created_at - INTERVAL 10 SECOND
        WHERE email = %s
        """,
        (email,),
    )


def code_from_db(server: Server, email: str, purpose: str = "REGISTER") -> str:
    assert server.db is not None
    row = server.db.query_one(
        """
        SELECT code
        FROM email_verification_codes
        WHERE email = %s AND purpose = %s
        ORDER BY id DESC
        LIMIT 1
        """,
        (email, purpose),
    )
    assert row is not None, f"no {purpose} code for {email}"
    return str(row["code"])


def insert_known_code(
    server: Server,
    email: str,
    *,
    purpose: str = "REGISTER",
    code: str = "123456",
    expires_in_seconds: int = 600,
    attempts: int = 0,
    consumed: bool = False,
) -> int:
    assert server.db is not None
    now = datetime.now()
    server.db.execute(
        """
        INSERT INTO email_verification_codes
            (email, purpose, code, attempts, expires_at, consumed_at, created_at)
        VALUES (%s, %s, %s, %s, %s, %s, %s)
        """,
        (
            email,
            purpose,
            code,
            attempts,
            now + timedelta(seconds=expires_in_seconds),
            now if consumed else None,
            now,
        ),
    )
    return int(server.db.scalar("SELECT LAST_INSERT_ID()"))


def register_with_email(
    server: Server,
    smtp: FakeSmtp,
    *,
    username: str,
    email: str | None = None,
    password: str = settings.DEFAULT_PASSWORD,
) -> tuple[dict, str]:
    email = email or f"{username}@example.com"
    send_email_code(server, email, purpose="REGISTER", smtp=smtp)
    code = code_from_db(server, email, "REGISTER")
    registered = server.api().post(
        "/api/v1/auth/register",
        json={
            "username": username,
            "email": email,
            "password": password,
            "emailCode": code,
        },
    ).assert_ok()
    return registered, code


def login_with_captcha(
    server: Server,
    account: str,
    password: str = settings.DEFAULT_PASSWORD,
) -> dict:
    assert server.db is not None
    captcha_id = insert_captcha(server.db, purpose="LOGIN")
    return server.api().post(
        "/api/v1/auth/login",
        json={
            "account": account,
            "password": password,
            "captchaId": captcha_id,
            "captchaCode": "ABCDE",
        },
    ).assert_ok()
