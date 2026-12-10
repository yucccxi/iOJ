from __future__ import annotations

import time

import pytest

from support import settings
from support.factories import register_user, unique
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


@pytest.mark.api
def test_token_from_another_secret_is_rejected(default_server, server_factory):
    user = register_user(default_server, username=unique("jwtsecret"))
    other = server_factory.start(
        ServerOptions(
            name="jwt-other-secret",
            db_name=settings.test_db_name("jwt_other"),
            jwt_secret="another-test-secret-key-with-enough-bytes",
        )
    )
    other.api().get("/api/v1/auth/me", token=user["token"]).assert_error(1002, status=401)


@pytest.mark.api
def test_short_lived_token_expires(server_factory):
    server = server_factory.start(
        ServerOptions(
            name="jwt-short",
            db_name=settings.test_db_name("jwt_short"),
            jwt_expiration="1s",
        )
    )
    user = register_user(server, username=unique("jwtshort"))
    token = user["token"]
    assert server.api().get("/api/v1/auth/me", token=token).code == 0
    time.sleep(2.2)
    server.api().get("/api/v1/auth/me", token=token).assert_error(1002, status=401)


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
