from __future__ import annotations

import pytest

from support import settings
from support.factories import login, register_user, unique


@pytest.mark.api
def test_register_login_profile_and_password_change(default_server):
    api = default_server.api()
    username = unique("alice")
    email = f"{username}@example.com"
    registered = register_user(
        default_server, username=username, email=email, nickname="Alice"
    )
    assert registered["username"] == username
    assert registered["nickname"] == "Alice"
    assert registered["role"] == "USER"
    assert registered["token"]
    assert registered["tokenType"] == "Bearer"
    user_id = registered["id"]

    token = login(default_server, username)["token"]
    me = api.get("/api/v1/auth/me", token=token).assert_ok()
    assert me["id"] == user_id
    assert me["username"] == username

    by_email = login(default_server, email)["token"]
    assert by_email

    public_profile = api.get(f"/api/v1/users/by-id/{user_id}").assert_ok()
    assert public_profile["username"] == username
    assert public_profile["solvedCount"] == 0
    assert public_profile["contributedCount"] == 0

    updated = api.patch(
        "/api/v1/users/me", token=token, json={"nickname": "Alice Updated"}
    ).assert_ok()
    assert updated["nickname"] == "Alice Updated"
    assert api.get("/api/v1/users/me", token=token).assert_ok()["nickname"] == "Alice Updated"

    api.put(
        "/api/v1/users/me/password",
        token=token,
        json={"oldPassword": settings.DEFAULT_PASSWORD, "newPassword": "newpassword123"},
    ).assert_ok()

    # Changing the password invalidates all previously issued tokens.
    api.get("/api/v1/auth/me", token=token).assert_error(1002, status=401)
    api.post(
        "/api/v1/auth/login",
        json={"account": username, "password": settings.DEFAULT_PASSWORD},
    ).assert_error(2005, status=401)
    new_token = login(default_server, username, "newpassword123")["token"]
    assert api.get("/api/v1/auth/me", token=new_token).assert_ok()["username"] == username


@pytest.mark.api
def test_duplicate_username_and_email_are_rejected(default_server):
    api = default_server.api()
    username = unique("dupe")
    email = f"{username}@example.com"
    register_user(default_server, username=username, email=email)

    api.post(
        "/api/v1/auth/register",
        json={
            "username": username,
            "email": f"other-{email}",
            "password": settings.DEFAULT_PASSWORD,
        },
    ).assert_error(2002, status=409)

    api.post(
        "/api/v1/auth/register",
        json={
            "username": unique("other"),
            "email": email,
            "password": settings.DEFAULT_PASSWORD,
        },
    ).assert_error(2003, status=409)


@pytest.mark.api
def test_bad_credentials_and_registration_validation(default_server):
    api = default_server.api()
    username = unique("badcred")
    register_user(default_server, username=username)

    api.post(
        "/api/v1/auth/login",
        json={"account": username, "password": "wrong-password"},
    ).assert_error(2005, status=401)
    api.post(
        "/api/v1/auth/login",
        json={"account": unique("missing"), "password": settings.DEFAULT_PASSWORD},
    ).assert_error(2005, status=401)

    api.post(
        "/api/v1/auth/register",
        json={"username": "x", "email": "not-an-email", "password": "short"},
    ).assert_error(1001, status=400)


@pytest.mark.api
def test_ban_invalidates_old_tokens_and_blocks_login(default_server, admin_token):
    api = default_server.api()
    user = register_user(default_server, username=unique("banned"))
    token = user["token"]
    assert api.get("/api/v1/auth/me", token=token).code == 0

    api.patch(
        f"/api/v1/admin/users/{user['id']}/status",
        token=admin_token,
        json={"status": "BANNED"},
    ).assert_ok()

    api.get("/api/v1/auth/me", token=token).assert_error(1002, status=401)
    api.post(
        "/api/v1/auth/login",
        json={"account": user["username"], "password": settings.DEFAULT_PASSWORD},
    ).assert_error(2004, status=403)

    api.patch(
        f"/api/v1/admin/users/{user['id']}/status",
        token=admin_token,
        json={"status": "ACTIVE"},
    ).assert_ok()
    assert login(default_server, user["username"])["token"]


@pytest.mark.api
def test_admin_cannot_ban_or_demote_self(default_server, admin_token):
    api = default_server.api()
    me = api.get("/api/v1/auth/me", token=admin_token).assert_ok()
    api.patch(
        f"/api/v1/admin/users/{me['id']}/status",
        token=admin_token,
        json={"status": "BANNED"},
    ).assert_error(1000, status=400)
    api.patch(
        f"/api/v1/admin/users/{me['id']}/role",
        token=admin_token,
        json={"role": "USER"},
    ).assert_error(1000, status=400)


@pytest.mark.api
def test_logout_all_returns_a_fresh_token_and_invalidates_old_one(default_server):
    api = default_server.api()
    user = register_user(default_server, username=unique("logout"))
    old_token = user["token"]
    response = api.post("/api/v1/auth/logout-all", token=old_token).assert_ok()
    new_token = response["token"]
    assert new_token != old_token
    api.get("/api/v1/auth/me", token=old_token).assert_error(1002, status=401)
    api.get("/api/v1/auth/me", token=new_token).assert_ok()


@pytest.mark.api
def test_admin_user_list_and_role_change(default_server, admin_token):
    api = default_server.api()
    user = register_user(default_server, username=unique("promote"))
    page = api.get(
        "/api/v1/admin/users", token=admin_token, params={"keyword": user["username"]}
    ).assert_ok()
    assert page["total"] == 1
    assert page["items"][0]["id"] == user["id"]

    api.patch(
        f"/api/v1/admin/users/{user['id']}/role",
        token=admin_token,
        json={"role": "ADMIN"},
    ).assert_ok()
    promoted = login(default_server, user["username"])
    assert promoted["user"]["role"] == "ADMIN"
    # The role is reloaded from the database on every request, so the old token works too.
    assert api.get("/api/v1/admin/users", token=user["token"]).code == 0
