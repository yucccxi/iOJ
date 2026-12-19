from __future__ import annotations

import pytest

from support.factories import (
    create_problem,
    register_user,
    replace_testcases,
    submit_problem,
    unique,
)


def _scope_by_name(api, name: str) -> dict | None:
    for scope in api.get("/api/v1/meta/scopes").assert_ok():
        if scope["name"] == name:
            return scope
    return None


@pytest.mark.api
def test_admin_manages_tags_and_scopes(default_server, admin_token):
    api = default_server.api()
    user = register_user(default_server, username=unique("meta"))

    api.post(
        "/api/v1/admin/tags", token=user["token"], json={"name": "forbidden"}
    ).assert_error(1003, status=403)
    api.post(
        "/api/v1/admin/scopes", token=user["token"], json={"name": "forbidden"}
    ).assert_error(1003, status=403)

    tag_name = unique("tag")
    tag = api.post(
        "/api/v1/admin/tags", token=admin_token, json={"name": tag_name}
    ).assert_ok()
    assert tag["problemCount"] == 0
    api.post(
        "/api/v1/admin/tags", token=admin_token, json={"name": tag_name}
    ).assert_error(1005, status=409)

    scope_name = unique("scope")
    scope = api.post(
        "/api/v1/admin/scopes", token=admin_token, json={"name": scope_name}
    ).assert_ok()
    api.post(
        "/api/v1/admin/scopes", token=admin_token, json={"name": scope_name}
    ).assert_error(1005, status=409)

    local = _scope_by_name(api, "LOCAL")
    assert local is not None
    api.put(
        f"/api/v1/admin/scopes/{local['id']}",
        token=admin_token,
        json={"name": "NotLocal"},
    ).assert_error(1005, status=409)
    api.delete(f"/api/v1/admin/scopes/{local['id']}", token=admin_token).assert_error(
        1005, status=409
    )

    problem = create_problem(
        default_server,
        user["token"],
        title=unique("Tagged "),
        tags=[tag["id"]],
    )
    # Local problems always use the LOCAL scope even if a client sends a scope id.
    assert problem["scopeName"] == "LOCAL"
    assert problem["tags"][0]["id"] == tag["id"]

    tags = {item["id"]: item for item in api.get("/api/v1/meta/tags").assert_ok()}
    # Draft problems do not count toward public tag usage.
    assert tags[tag["id"]]["problemCount"] == 0
    replace_testcases(
        default_server, user["token"], problem["id"], [{"input": "1\n", "output": "1\n"}]
    )
    problem = submit_problem(default_server, user["token"], problem["id"])
    assert problem["status"] == "PUBLISHED"
    tags = {item["id"]: item for item in api.get("/api/v1/meta/tags").assert_ok()}
    assert tags[tag["id"]]["problemCount"] == 1

    api.delete(f"/api/v1/admin/tags/{tag['id']}", token=admin_token).assert_error(
        1005, status=409
    )
    renamed = api.put(
        f"/api/v1/admin/tags/{tag['id']}", token=admin_token, json={"name": unique("renamed")}
    ).assert_ok()
    assert renamed["problemCount"] == 1
    assert api.get(f"/api/v1/problems/{problem['id']}").assert_ok()["tags"][0]["id"] == tag["id"]

    # force detaches the tag before deleting it.
    api.delete(
        f"/api/v1/admin/tags/{tag['id']}", token=admin_token, params={"force": "true"}
    ).assert_ok()
    assert api.get(f"/api/v1/problems/{problem['id']}").assert_ok()["tags"] == []

    # The scope is unused by local problems and can be deleted.
    api.delete(f"/api/v1/admin/scopes/{scope['id']}", token=admin_token).assert_ok()
    assert _scope_by_name(api, scope_name) is None


@pytest.mark.api
def test_unknown_tag_and_scope_are_rejected(default_server, admin_token):
    api = default_server.api()
    user = register_user(default_server, username=unique("metabad"))

    api.post(
        "/api/v1/problems",
        token=user["token"],
        json={
            "title": unique("BadTag "),
            "difficulty": "EASY",
            "problemType": "STANDARD",
            "description": "x",
            "tagIds": [999999],
        },
    ).assert_error(1000, status=400)

    api.put(
        "/api/v1/admin/scopes/999999",
        token=admin_token,
        json={"name": "missing"},
    ).assert_error(1004, status=404)
    api.delete("/api/v1/admin/scopes/999999", token=admin_token).assert_error(1004, status=404)
    api.delete("/api/v1/admin/tags/999999", token=admin_token).assert_error(1004, status=404)
