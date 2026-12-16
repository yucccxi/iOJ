from __future__ import annotations

import re
import time
from datetime import timedelta

import pytest

from support import settings
from support.captcha import insert_captcha, issue_captcha
from support.email_flow import register_with_email
from support.factories import unique

CAPTCHA_RATE_LIMIT_MESSAGE = re.compile(r"图形验证码获取过于频繁，请 (\d+) 秒后再试")


def _assert_captcha_rate_limited(response) -> int:
    response.assert_error(1006, status=429)
    match = CAPTCHA_RATE_LIMIT_MESSAGE.fullmatch(response.message or "")
    assert match is not None, response.describe()
    wait_seconds = int(match.group(1))
    assert 1 <= wait_seconds <= 2, response.describe()
    return wait_seconds


@pytest.mark.api
def test_captcha_issue_contract(auth_server):
    response = issue_captcha(auth_server.api(), "LOGIN").assert_ok()
    assert len(response["captchaId"]) == 32
    assert response["image"].startswith("data:image/png;base64,")
    assert response["expiresInSeconds"] == 120

    auth_server.api().post("/api/v1/captcha", json={"purpose": "UNKNOWN"}).assert_error(
        1000, status=400
    )
    auth_server.api().post("/api/v1/captcha", json={}).assert_error(1001, status=400)


@pytest.mark.api
def test_captcha_gates_login_and_is_single_use(auth_server, smtp_server):
    username = unique("captchauser")
    email = f"{username}@example.com"
    register_with_email(auth_server, smtp_server, username=username, email=email)
    api = auth_server.api()

    api.post(
        "/api/v1/auth/login",
        json={"account": username, "password": "password123"},
    ).assert_error(2010, status=400)

    wrong_purpose = insert_captcha(auth_server.db, purpose="EMAIL_SENDING")
    api.post(
        "/api/v1/auth/login",
        json={
            "account": username,
            "password": "password123",
            "captchaId": wrong_purpose,
            "captchaCode": "ABCDE",
        },
    ).assert_error(2010, status=400)

    captcha_id = insert_captcha(auth_server.db, purpose="LOGIN")
    logged_in = api.post(
        "/api/v1/auth/login",
        json={
            "account": username,
            "password": "password123",
            "captchaId": captcha_id,
            "captchaCode": "ABCDE",
        },
    ).assert_ok()
    assert logged_in["token"]

    api.post(
        "/api/v1/auth/login",
        json={
            "account": username,
            "password": "password123",
            "captchaId": captcha_id,
            "captchaCode": "ABCDE",
        },
    ).assert_error(2010, status=400)

    consumed = auth_server.db.query_one(
        "SELECT consumed_at FROM captcha_challenges WHERE id = %s", (captcha_id,)
    )
    assert consumed is not None and consumed["consumed_at"] is not None


@pytest.mark.api
def test_captcha_attempt_limit_expiry_and_consumed(auth_server, smtp_server):
    username = unique("captchaedge")
    register_with_email(
        auth_server, smtp_server, username=username, email=f"{username}@example.com"
    )
    api = auth_server.api()

    captcha_id = insert_captcha(auth_server.db, purpose="LOGIN")
    for _ in range(3):
        api.post(
            "/api/v1/auth/login",
            json={
                "account": username,
                "password": "password123",
                "captchaId": captcha_id,
                "captchaCode": "ZZZZZ",
            },
        ).assert_error(2010, status=400)
    api.post(
        "/api/v1/auth/login",
        json={
            "account": username,
            "password": "password123",
            "captchaId": captcha_id,
            "captchaCode": "ABCDE",
        },
    ).assert_error(2010, status=400)

    expired = insert_captcha(auth_server.db, purpose="LOGIN", ttl_seconds=-1)
    api.post(
        "/api/v1/auth/login",
        json={
            "account": username,
            "password": "password123",
            "captchaId": expired,
            "captchaCode": "ABCDE",
        },
    ).assert_error(2010, status=400)

    consumed = insert_captcha(
        auth_server.db, purpose="LOGIN", consumed_at=settings.now_local() - timedelta(seconds=1)
    )
    api.post(
        "/api/v1/auth/login",
        json={
            "account": username,
            "password": "password123",
            "captchaId": consumed,
            "captchaCode": "ABCDE",
        },
    ).assert_error(2010, status=400)


@pytest.mark.api
def test_captcha_rate_limit(captcha_limit_server):
    api = captcha_limit_server.api()
    headers = {"X-Forwarded-For": "203.0.113.41"}
    other_headers = {"X-Forwarded-For": "203.0.113.42"}

    issue_captcha(api, "LOGIN", headers=headers).assert_ok()
    accepted_at = time.monotonic()

    # The interval is shared by all CAPTCHA purposes, and rejected requests issue no challenge.
    _assert_captcha_rate_limited(issue_captcha(api, "EMAIL_SENDING", headers=headers))
    rows = captcha_limit_server.db.scalar(
        "SELECT COUNT(*) FROM captcha_challenges WHERE client_ip = %s",
        ("203.0.113.41",),
    )
    assert rows == 1

    # A different IP has an independent interval.
    issue_captcha(api, "LOGIN", headers=other_headers).assert_ok()

    # A rejected retry part-way through must not extend the cooldown.
    time.sleep(max(0.0, accepted_at + 1.0 - time.monotonic()))
    _assert_captcha_rate_limited(issue_captcha(api, "LOGIN", headers=headers))

    time.sleep(max(0.0, accepted_at + 2.3 - time.monotonic()))
    issue_captcha(api, "LOGIN", headers=headers).assert_ok()


@pytest.mark.api
def test_captcha_rate_limit_disabled(auth_server):
    api = auth_server.api()
    headers = {"X-Forwarded-For": "203.0.113.50"}
    for _ in range(3):
        issue_captcha(api, "LOGIN", headers=headers).assert_ok()


@pytest.mark.api
def test_email_code_endpoint_requires_captcha(auth_server):
    auth_server.api().post(
        "/api/v1/auth/email-codes",
        json={"email": "nobody@example.com"},
    ).assert_error(2010, status=400)
