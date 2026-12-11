from __future__ import annotations

import secrets

import pytest

from support.factories import register_user, unique


@pytest.mark.api
def test_public_profile_by_id_and_username(default_server):
    api = default_server.api()
    username = unique("Profile")
    user = register_user(default_server, username=username, nickname="Profile Nick")

    by_id = api.get(f"/api/v1/users/by-id/{user['id']}").assert_ok()
    by_username = api.get(f"/api/v1/users/by-username/{username}").assert_ok()

    assert by_id == by_username
    assert by_id["id"] == user["id"]
    assert by_id["username"] == username
    assert by_id["nickname"] == "Profile Nick"
    assert by_id["solvedCount"] == 0
    assert by_id["contributedCount"] == 0
    assert {"email", "status", "passwordHash"}.isdisjoint(by_id)

    for variant in (username.lower(), username.upper(), username.swapcase()):
        assert api.get(f"/api/v1/users/by-username/{variant}").assert_ok() == by_id


@pytest.mark.api
def test_username_lookup_does_not_match_nickname(default_server):
    api = default_server.api()
    nickname = unique("nick")
    first = register_user(default_server, username=unique("NickOne"), nickname=nickname)
    second = register_user(default_server, username=unique("NickTwo"), nickname=nickname)

    api.get(f"/api/v1/users/by-username/{nickname}").assert_error(2001, status=404)

    assert api.get(f"/api/v1/users/by-id/{first['id']}").assert_ok()["nickname"] == nickname
    assert api.get(f"/api/v1/users/by-id/{second['id']}").assert_ok()["nickname"] == nickname
    assert (
        api.get(f"/api/v1/users/by-username/{first['username']}").assert_ok()["id"]
        == first["id"]
    )
    assert (
        api.get(f"/api/v1/users/by-username/{second['username']}").assert_ok()["id"]
        == second["id"]
    )


@pytest.mark.api
def test_numeric_username_is_not_treated_as_id(default_server):
    api = default_server.api()
    username = f"9{secrets.randbelow(10**11):011d}"
    user = register_user(default_server, username=username)

    profile = api.get(f"/api/v1/users/by-username/{username}").assert_ok()
    assert profile["id"] == user["id"]
    assert profile["username"] == username


@pytest.mark.api
def test_profile_lookup_errors_and_removed_route(default_server):
    api = default_server.api()
    user = register_user(default_server, username=unique("LookupErr"))

    api.get(f"/api/v1/users/by-id/{user['id'] + 1_000_000}").assert_error(2001, status=404)
    api.get(f"/api/v1/users/by-username/{unique('missing')}").assert_error(2001, status=404)
    api.get("/api/v1/users/by-id/not-a-number").assert_error(1000, status=400)
    api.get(f"/api/v1/users/{user['id']}").assert_error(1004, status=404)


@pytest.mark.api
def test_profile_lookup_reflects_nickname_update(default_server):
    api = default_server.api()
    username = unique("Renamed")
    user = register_user(default_server, username=username, nickname="Before Rename")

    api.patch(
        "/api/v1/users/me",
        token=user["token"],
        json={"nickname": "After Rename"},
    ).assert_ok()

    by_id = api.get(f"/api/v1/users/by-id/{user['id']}").assert_ok()
    by_username = api.get(f"/api/v1/users/by-username/{username}").assert_ok()
    assert by_id["nickname"] == "After Rename"
    assert by_username["nickname"] == "After Rename"
    assert by_username["username"] == username
