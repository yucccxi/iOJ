from __future__ import annotations

from datetime import timedelta

import pytest

from support import settings
from support.captcha import insert_captcha, issue_captcha
from support.email_flow import login_with_captcha, register_with_email
from support.factories import unique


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
    captcha_limit_server.db.execute("DELETE FROM captcha_challenges")
    assert issue_captcha(api, "LOGIN").code == 0
    assert issue_captcha(api, "LOGIN").code == 0
    issue_captcha(api, "LOGIN").assert_error(1006, status=429)


@pytest.mark.api
def test_email_code_endpoint_requires_captcha(auth_server):
    auth_server.api().post(
        "/api/v1/auth/email-codes",
        json={"email": "nobody@example.com"},
    ).assert_error(2010, status=400)


@pytest.mark.api
def test_login_with_known_captcha_helper(auth_server, smtp_server):
    username = unique("captchalogin")
    register_with_email(
        auth_server, smtp_server, username=username, email=f"{username}@example.com"
    )
    assert login_with_captcha(auth_server, username)["token"]
