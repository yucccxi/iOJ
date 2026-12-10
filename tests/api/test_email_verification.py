from __future__ import annotations

import pytest

from support.email_flow import (
    clear_email_cooldown,
    code_from_db,
    send_email_code,
    send_email_code_raw,
)
from support.factories import register_user, unique


@pytest.mark.api
def test_email_code_delivery_and_registration(auth_server, smtp_server):
    username = unique("email")
    email = f"{username}@example.com"
    api = auth_server.api()

    sent = send_email_code(auth_server, email, purpose="REGISTER", smtp=smtp_server)
    assert sent["expiresInSeconds"] == 600
    assert sent["resendAfterSeconds"] == 1

    code = code_from_db(auth_server, email, "REGISTER")
    mail = smtp_server.wait_for_mail(email)
    assert "iOJ" in mail.subject or "验证码" in mail.subject
    assert code in mail.body()

    registered = api.post(
        "/api/v1/auth/register",
        json={
            "username": username,
            "email": email,
            "password": "password123",
            "emailCode": code,
        },
    ).assert_ok()
    assert registered["token"]
    row = auth_server.db.query_one(
        "SELECT consumed_at FROM email_verification_codes WHERE email = %s ORDER BY id DESC LIMIT 1",
        (email,),
    )
    assert row is not None and row["consumed_at"] is not None


@pytest.mark.api
def test_email_code_cooldown_and_hourly_quota(auth_server):
    email = f"{unique('quota')}@example.com"
    send_email_code_raw(auth_server, email, purpose="REGISTER").assert_ok()
    send_email_code_raw(auth_server, email, purpose="REGISTER").assert_error(2008, status=429)

    clear_email_cooldown(auth_server, email)
    send_email_code_raw(auth_server, email, purpose="REGISTER").assert_ok()
    clear_email_cooldown(auth_server, email)
    send_email_code_raw(auth_server, email, purpose="REGISTER").assert_ok()

    # max-per-hour is 3 for the auth server; the fourth send is rejected even after the cooldown.
    clear_email_cooldown(auth_server, email)
    send_email_code_raw(auth_server, email, purpose="REGISTER").assert_error(2008, status=429)


@pytest.mark.api
def test_email_code_wrong_attempts_invalidate_code(auth_server, smtp_server):
    username = unique("attempt")
    email = f"{username}@example.com"
    send_email_code(auth_server, email, purpose="REGISTER", smtp=smtp_server)
    code = code_from_db(auth_server, email, "REGISTER")
    api = auth_server.api()

    for _ in range(3):
        api.post(
            "/api/v1/auth/register",
            json={
                "username": unique("wrong"),
                "email": email,
                "password": "password123",
                "emailCode": "000000",
            },
        ).assert_error(2007, status=400)

    api.post(
        "/api/v1/auth/register",
        json={
            "username": username,
            "email": email,
            "password": "password123",
            "emailCode": code,
        },
    ).assert_error(2007, status=400)


@pytest.mark.api
def test_expired_email_code_is_rejected(auth_server):
    email = f"{unique('expired')}@example.com"
    send_email_code(auth_server, email, purpose="REGISTER")
    auth_server.db.execute(
        "UPDATE email_verification_codes SET expires_at = %s WHERE email = %s",
        ("2000-01-01 00:00:00", email),
    )
    auth_server.api().post(
        "/api/v1/auth/register",
        json={
            "username": unique("expireduser"),
            "email": email,
            "password": "password123",
            "emailCode": code_from_db(auth_server, email, "REGISTER"),
        },
    ).assert_error(2007, status=400)


@pytest.mark.api
def test_registration_requires_email_code_when_enabled(auth_server):
    auth_server.api().post(
        "/api/v1/auth/register",
        json={
            "username": unique("nocode"),
            "email": f"{unique('nocode')}@example.com",
            "password": "password123",
        },
    ).assert_error(2007, status=400)


@pytest.mark.api
def test_email_feature_disabled(default_server):
    email = f"{unique('disabled')}@example.com"
    default_server.api().post(
        "/api/v1/auth/email-codes", json={"email": email}
    ).assert_error(1000, status=400)
    default_server.api().post(
        "/api/v1/auth/password-reset-codes", json={"email": email}
    ).assert_error(1000, status=400)


@pytest.mark.api
def test_registered_email_cannot_request_registration_code(auth_server, smtp_server):
    username = unique("existing")
    email = f"{username}@example.com"
    send_email_code(auth_server, email, purpose="REGISTER", smtp=smtp_server)
    auth_server.api().post(
        "/api/v1/auth/register",
        json={
            "username": username,
            "email": email,
            "password": "password123",
            "emailCode": code_from_db(auth_server, email, "REGISTER"),
        },
    ).assert_ok()
    send_email_code_raw(auth_server, email, purpose="REGISTER").assert_error(2003, status=409)


@pytest.mark.api
def test_register_without_email_code_service(default_server):
    # The default server has email-code disabled and registration works without a code.
    user = register_user(default_server, username=unique("plain"))
    assert user["token"]
