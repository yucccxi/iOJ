from __future__ import annotations

import pytest

from support.email_flow import (
    clear_email_cooldown,
    code_from_db,
    insert_known_code,
    login_with_captcha,
    register_with_email,
    send_email_code,
    send_email_code_raw,
)
from support.factories import admin_ban_user, unique


@pytest.mark.api
def test_password_reset_flow_and_token_invalidation(auth_server, smtp_server):
    username = unique("reset")
    email = f"{username}@example.com"
    registered, _ = register_with_email(
        auth_server, smtp_server, username=username, email=email
    )
    old_token = registered["token"]
    api = auth_server.api()

    clear_email_cooldown(auth_server, email)
    send_email_code(auth_server, email, purpose="RESET_PASSWORD", smtp=smtp_server)
    code = code_from_db(auth_server, email, "RESET_PASSWORD")
    api.post(
        "/api/v1/auth/password-resets",
        json={"email": email, "emailCode": code, "newPassword": "brandnew123"},
    ).assert_ok()

    api.get("/api/v1/auth/me", token=old_token).assert_error(1002, status=401)
    api.post(
        "/api/v1/auth/login",
        json={
            "account": username,
            "password": "password123",
            "captchaId": "",
            "captchaCode": "",
        },
    ).assert_error(2010, status=400)
    assert login_with_captcha(auth_server, username, "brandnew123")["token"]

    # The reset code is single use.
    api.post(
        "/api/v1/auth/password-resets",
        json={"email": email, "emailCode": code, "newPassword": "another123"},
    ).assert_error(2007, status=400)


@pytest.mark.api
def test_password_reset_unknown_and_banned_accounts(auth_server, smtp_server):
    unknown = f"{unique('unknown')}@example.com"
    send_email_code_raw(auth_server, unknown, purpose="RESET_PASSWORD").assert_error(
        2001, status=404
    )

    username = unique("bannedreset")
    email = f"{username}@example.com"
    registered, _ = register_with_email(
        auth_server, smtp_server, username=username, email=email
    )
    admin_ban_user(auth_server, auth_server.login_admin(), registered["id"])
    clear_email_cooldown(auth_server, email)
    send_email_code_raw(auth_server, email, purpose="RESET_PASSWORD").assert_error(
        2004, status=403
    )


@pytest.mark.api
def test_reset_code_purpose_attempts_and_expiry(auth_server, smtp_server):
    username = unique("resetedge")
    email = f"{username}@example.com"
    register_with_email(auth_server, smtp_server, username=username, email=email)
    api = auth_server.api()

    # A REGISTER-purpose code cannot be used to reset the password.
    insert_known_code(auth_server, email, purpose="REGISTER", code="111111")
    api.post(
        "/api/v1/auth/password-resets",
        json={"email": email, "emailCode": "111111", "newPassword": "newpassword123"},
    ).assert_error(2007, status=400)

    # Three wrong attempts invalidate the RESET code, including for the correct answer.
    insert_known_code(auth_server, email, purpose="RESET_PASSWORD", code="222222")
    for _ in range(3):
        api.post(
            "/api/v1/auth/password-resets",
            json={"email": email, "emailCode": "000000", "newPassword": "newpassword123"},
        ).assert_error(2007, status=400)
    api.post(
        "/api/v1/auth/password-resets",
        json={"email": email, "emailCode": "222222", "newPassword": "newpassword123"},
    ).assert_error(2007, status=400)

    # An expired reset code is rejected too.
    insert_known_code(
        auth_server,
        email,
        purpose="RESET_PASSWORD",
        code="333333",
        expires_in_seconds=-1,
    )
    api.post(
        "/api/v1/auth/password-resets",
        json={"email": email, "emailCode": "333333", "newPassword": "newpassword123"},
    ).assert_error(2007, status=400)


@pytest.mark.api
def test_password_reset_disabled(default_server):
    default_server.api().post(
        "/api/v1/auth/password-resets",
        json={
            "email": "nobody@example.com",
            "emailCode": "123456",
            "newPassword": "newpassword123",
        },
    ).assert_error(1000, status=400)


@pytest.mark.api
def test_password_reset_validation(auth_server):
    auth_server.api().post(
        "/api/v1/auth/password-resets",
        json={"email": "not-an-email", "emailCode": "123", "newPassword": "short"},
    ).assert_error(1001, status=400)
