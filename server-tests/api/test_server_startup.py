from __future__ import annotations

import pytest


@pytest.mark.api
def test_public_meta_endpoints(default_server):
    api = default_server.api()

    languages = api.get("/api/v1/meta/languages").assert_ok()
    codes = {item["code"] for item in languages}
    assert {"JAVA", "CPP", "C", "PYTHON3"} <= codes
    assert all(item["displayName"] for item in languages)

    tags = api.get("/api/v1/meta/tags").assert_ok()
    assert isinstance(tags, list)

    scopes = api.get("/api/v1/meta/scopes").assert_ok()
    assert any(scope["name"] == "LOCAL" for scope in scopes)


@pytest.mark.api
def test_catalog_and_anonymous_detail_are_public(default_server):
    api = default_server.api()
    catalog = api.get("/api/v1/catalog").assert_ok()
    assert "items" in catalog
    assert "total" in catalog


@pytest.mark.api
def test_anonymous_protected_endpoint_is_unauthorized(default_server):
    default_server.api().get("/api/v1/problems/mine").assert_error(1002, status=401)


@pytest.mark.api
def test_seed_admin_can_login(default_server):
    token = default_server.login_admin()
    assert token
    me = default_server.api().get("/api/v1/auth/me", token=token).assert_ok()
    assert me["username"] == "admin"
    assert me["role"] == "ADMIN"
