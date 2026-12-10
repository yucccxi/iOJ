from __future__ import annotations

from datetime import datetime

import pytest

from support.factories import unique


@pytest.mark.api
def test_external_catalog_rows_and_scope_rename(default_server, admin_token):
    api = default_server.api()
    scope = api.post(
        "/api/v1/admin/scopes", token=admin_token, json={"name": unique("External ")}
    ).assert_ok()
    tag = api.post(
        "/api/v1/admin/tags", token=admin_token, json={"name": unique("exttag")}
    ).assert_ok()

    url = f"https://example.com/{unique('problem')}"
    default_server.db.execute(
        """
        INSERT INTO external_problems
            (scope_id, code, title, rating, difficulty, `time`, submit_count,
             accepted_count, url, created_at, updated_at)
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
        """,
        (
            scope["id"],
            unique("EXT_"),
            "External Problem",
            1500,
            "MEDIUM",
            datetime(2024, 1, 2, 3, 4, 5),
            42,
            17,
            url,
            datetime.now(),
            datetime.now(),
        ),
    )
    external_id = default_server.db.scalar(
        "SELECT id FROM external_problems WHERE url = %s", (url,)
    )
    default_server.db.execute(
        "INSERT INTO external_problem_tags (external_problem_id, tag_id) VALUES (%s, %s)",
        (external_id, tag["id"]),
    )

    page = api.get("/api/v1/catalog", params={"scopeId": scope["id"]}).assert_ok()
    assert page["total"] == 1
    item = page["items"][0]
    assert item["id"] == external_id
    assert item["title"] == "External Problem"
    assert item["code"].startswith("EXT_")
    assert item["url"] == url
    assert item["authorId"] is None
    assert item["authorNickname"] is None
    assert item["rating"] == 1500
    assert item["difficulty"] == "MEDIUM"
    assert item["scopeName"] == scope["name"]
    assert item["submitCount"] == 42
    assert item["acceptedCount"] == 17
    assert item["tags"][0]["id"] == tag["id"]

    by_tag = api.get(
        "/api/v1/catalog", params={"tagId": tag["id"], "tagMatch": "ALL"}
    ).assert_ok()
    assert any(entry["id"] == external_id for entry in by_tag["items"])

    sorted_by_rating = api.get(
        "/api/v1/catalog", params={"scopeId": scope["id"], "sort": "RATING"}
    ).assert_ok()
    assert sorted_by_rating["items"][0]["id"] == external_id

    # Renaming a scope is reflected in the catalog immediately.
    renamed_name = unique("Renamed ")
    api.put(
        f"/api/v1/admin/scopes/{scope['id']}",
        token=admin_token,
        json={"name": renamed_name},
    ).assert_ok()
    renamed = api.get("/api/v1/catalog", params={"scopeId": scope["id"]}).assert_ok()
    assert renamed["items"][0]["scopeName"] == renamed_name

    # A scope still referenced by an external row cannot be deleted.
    api.delete(f"/api/v1/admin/scopes/{scope['id']}", token=admin_token).assert_error(
        1005, status=409
    )
    default_server.db.execute(
        "DELETE FROM external_problems WHERE id = %s", (external_id,)
    )
    api.delete(f"/api/v1/admin/scopes/{scope['id']}", token=admin_token).assert_ok()
