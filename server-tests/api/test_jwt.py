from __future__ import annotations

import pytest

from support import settings
from support.factories import register_user, unique
from support.jwt import make_hs256_token
from support.server import ServerOptions


@pytest.mark.api
def test_tampered_and_malformed_tokens_are_rejected(default_server):
    user = register_user(default_server, username=unique("jwt"))
    token = user["token"]
    api = default_server.api()

    assert api.get("/api/v1/auth/me", token=token).code == 0
    parts = token.split(".")
    parts[2] = ("A" if parts[2][0] != "A" else "B") + parts[2][1:]
    tampered = ".".join(parts)
    api.get("/api/v1/auth/me", token=tampered).assert_error(1002, status=401)
    api.get("/api/v1/auth/me", token="not-a-jwt").assert_error(1002, status=401)
    api.get("/api/v1/auth/me").assert_error(1002, status=401)
    api.get("/api/v1/auth/me", token="").assert_error(1002, status=401)


def _token_version(server, user_id: int) -> int:
    return int(
        server.db.scalar(
            "SELECT token_version FROM users WHERE id = %s", (user_id,)
        )
    )


@pytest.mark.api
def test_token_from_another_secret_is_rejected(default_server):
    user = register_user(default_server, username=unique("jwtsecret"))
    forged = make_hs256_token(
        "another-test-secret-key-with-enough-bytes",
        user_id=user["id"],
        username=user["username"],
        role=user["role"],
        token_version=_token_version(default_server, user["id"]),
    )
    default_server.api().get("/api/v1/auth/me", token=forged).assert_error(
        1002, status=401
    )


@pytest.mark.api
def test_short_lived_token_expires(default_server):
    user = register_user(default_server, username=unique("jwtshort"))
    api = default_server.api()
    claims = {
        "user_id": user["id"],
        "username": user["username"],
        "role": user["role"],
        "token_version": _token_version(default_server, user["id"]),
    }
    valid = make_hs256_token(settings.JWT_SECRET, ttl_seconds=60, **claims)
    assert api.get("/api/v1/auth/me", token=valid).assert_ok()["id"] == user["id"]

    expired = make_hs256_token(settings.JWT_SECRET, ttl_seconds=-60, **claims)
    api.get("/api/v1/auth/me", token=expired).assert_error(1002, status=401)


@pytest.mark.api
def test_weak_jwt_secret_refuses_to_start(server_factory):
    from support.server import Server

    candidate = Server(
        server_factory.mysql,
        ServerOptions(
            name="jwt-weak",
            db_name=settings.test_db_name("jwt_weak"),
            jwt_secret="too-short",
        ),
        server_factory.run_dir,
    )
    with pytest.raises(Exception) as excinfo:
        candidate.start()
    assert "32" in str(excinfo.value) or "secret" in str(excinfo.value).lower()
    candidate.close()
