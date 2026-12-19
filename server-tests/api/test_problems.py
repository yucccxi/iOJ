from __future__ import annotations

import pytest

from support.factories import (
    create_problem,
    create_problem_with_case,
    register_user,
    unique,
)


@pytest.mark.api
def test_problem_crud_and_public_detail(default_server):
    api = default_server.api()
    user = register_user(default_server, username=unique("author"), nickname="Author")
    token = user["token"]
    tags = api.get("/api/v1/meta/tags").assert_ok()
    tag_ids = [tag["id"] for tag in tags[:2]]

    problem = create_problem(
        default_server,
        token,
        title="A+B Problem",
        difficulty="EASY",
        samples=[{"input": "1 2\n", "output": "3\n", "explanation": "sum"}],
        tags=tag_ids,
    )
    problem_id = problem["id"]
    assert problem["status"] == "DRAFT"
    assert problem["scopeName"] == "LOCAL"
    assert problem["authorId"] == user["id"]
    assert problem["authorNickname"] == "Author"
    assert problem["rating"] == -1
    assert {tag["id"] for tag in problem["tags"]} == set(tag_ids)
    assert problem["samples"][0]["input"] == "1 2\n"

    api.get(f"/api/v1/problems/{problem_id}").assert_error(3002, status=403)
    anonymous = api.get(f"/api/v1/problems/{problem_id}", token=token).assert_ok()
    assert anonymous["title"] == "A+B Problem"
    assert anonymous["hasChecker"] is False

    updated = api.put(
        f"/api/v1/problems/{problem_id}",
        token=token,
        json={
            "title": "A+B Problem v2",
            "difficulty": "MEDIUM",
            "problemType": "STANDARD",
            "rating": 1200,
            "description": "new statement",
            "timeLimitMs": 3000,
            "memoryLimitMb": 512,
            "samples": [],
            "tagIds": [],
        },
    ).assert_ok()
    assert updated["title"] == "A+B Problem v2"
    assert updated["difficulty"] == "MEDIUM"
    assert updated["rating"] == 1200
    assert updated["samples"] == []
    assert updated["tags"] == []

    # Deleting is only allowed in DRAFT.
    api.delete(f"/api/v1/problems/{problem_id}", token=token).assert_ok()
    api.get(f"/api/v1/problems/{problem_id}").assert_error(3001, status=404)


@pytest.mark.api
def test_problem_permissions_and_validation(default_server):
    api = default_server.api()
    owner = register_user(default_server, username=unique("owner"))
    other = register_user(default_server, username=unique("other"))
    problem = create_problem(default_server, owner["token"], title=unique("Owned "))
    problem_id = problem["id"]

    api.put(
        f"/api/v1/problems/{problem_id}",
        token=other["token"],
        json={"title": "hijack", "difficulty": "EASY", "problemType": "STANDARD", "description": "x"},
    ).assert_error(1003, status=403)
    api.delete(f"/api/v1/problems/{problem_id}", token=other["token"]).assert_error(1003, status=403)
    api.get(
        f"/api/v1/problems/{problem_id}/testcases", token=other["token"]
    ).assert_error(1003, status=403)

    api.post(
        "/api/v1/problems",
        token=owner["token"],
        json={"title": "bad", "difficulty": "UNKNOWN", "problemType": "STANDARD", "description": "x"},
    ).assert_error(1000, status=400)
    api.post(
        "/api/v1/problems",
        token=owner["token"],
        json={"title": "", "difficulty": "EASY", "problemType": "STANDARD", "description": "x"},
    ).assert_error(1001, status=400)
    api.post(
        "/api/v1/problems",
        token=owner["token"],
        json={
            "title": "bad tag",
            "difficulty": "EASY",
            "problemType": "STANDARD",
            "description": "x",
            "tagIds": [999999],
        },
    ).assert_error(1000, status=400)

    # Administrators can manage any problem.
    admin = default_server.login_admin()
    admin_update = api.put(
        f"/api/v1/problems/{problem_id}",
        token=admin,
        json={"title": "Admin Edit", "difficulty": "HARD", "problemType": "STANDARD", "description": "x"},
    ).assert_ok()
    assert admin_update["title"] == "Admin Edit"


@pytest.mark.api
def test_review_queue_hides_unpublished_problem(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("reviewer"), nickname="Reviewer")
    problem = create_problem(review_server, author["token"], title=unique("Pending "))
    problem_id = problem["id"]
    assert problem["status"] == "DRAFT"

    api.get(f"/api/v1/problems/{problem_id}").assert_error(3002, status=403)
    assert api.get(f"/api/v1/problems/{problem_id}", token=author["token"]).code == 0

    admin = review_server.login_admin()
    # Publishing an empty problem is rejected; add a case first.
    api.patch(
        f"/api/v1/admin/problems/{problem_id}/status",
        token=admin,
        json={"status": "PUBLISHED"},
    ).assert_error(3003, status=400)

    api.put(
        f"/api/v1/problems/{problem_id}/testcases",
        token=author["token"],
        json=[{"input": "1\n", "output": "2\n"}],
    ).assert_ok()
    submitted = review_server.api().patch(
        f"/api/v1/problems/{problem_id}/status",
        token=author["token"],
        json={"status": "PENDING_REVIEW"},
    ).assert_ok()
    assert submitted["status"] == "PENDING_REVIEW"

    pending = api.get(
        "/api/v1/admin/problems",
        token=admin,
        params={"status": "PENDING_REVIEW", "keyword": problem["title"]},
    ).assert_ok()
    assert pending["total"] == 1

    api.patch(
        f"/api/v1/admin/problems/{problem_id}/status",
        token=admin,
        json={"status": "PUBLISHED"},
    ).assert_ok()
    assert api.get(f"/api/v1/problems/{problem_id}").code == 0

    # Administrators can set any remaining status, including back to DRAFT.
    api.patch(
        f"/api/v1/admin/problems/{problem_id}/status",
        token=admin,
        json={"status": "DRAFT"},
    ).assert_ok()
    api.get(f"/api/v1/problems/{problem_id}").assert_error(3002, status=403)

    api.patch(
        f"/api/v1/admin/problems/{problem_id}/status",
        token=admin,
        json={"status": "HIDDEN"},
    ).assert_error(1000, status=400)


@pytest.mark.api
def test_catalog_search_filters_and_pagination(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("catalog"))
    token = author["token"]
    tag = api.get("/api/v1/meta/tags").assert_ok()[0]

    alpha = create_problem_with_case(
        default_server,
        token,
        title=unique("Alpha "),
        difficulty="EASY",
        rating=800,
        tags=[tag["id"]],
    )
    beta = create_problem_with_case(
        default_server,
        token,
        title=unique("Beta "),
        difficulty="HARD",
        rating=2400,
    )

    page = api.get(
        "/api/v1/catalog", params={"keyword": alpha["title"], "scopeId": alpha["scopeId"]}
    ).assert_ok()
    assert page["total"] == 1
    assert page["items"][0]["id"] == alpha["id"]
    assert page["items"][0]["url"] is None
    assert page["items"][0]["authorId"] == author["id"]

    assert api.get("/api/v1/catalog", params={"rating": 800, "keyword": alpha["title"]}).assert_ok()[
        "total"
    ] == 1
    assert api.get(
        "/api/v1/catalog", params={"minRating": 2000, "keyword": alpha["title"][:4]}
    ).assert_ok()["total"] == 0
    assert api.get(
        "/api/v1/catalog", params={"difficulty": "HARD", "keyword": beta["title"]}
    ).assert_ok()["total"] == 1
    assert api.get(
        "/api/v1/catalog", params={"tagId": tag["id"], "keyword": alpha["title"]}
    ).assert_ok()["total"] == 1

    paged = api.get("/api/v1/catalog", params={"page": 1, "size": 1}).assert_ok()
    assert paged["page"] == 1
    assert paged["size"] == 1
    assert len(paged["items"]) == 1

    api.get("/api/v1/catalog", params={"sort": "RATING"}).assert_error(1000, status=400)


@pytest.mark.api
def test_problem_mine_listing(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("mine"))
    other = register_user(default_server, username=unique("mineother"))
    first = create_problem(default_server, author["token"], title=unique("Mine1 "))
    second = create_problem(default_server, author["token"], title=unique("Mine2 "))
    create_problem(default_server, other["token"], title=unique("Other "))

    mine = api.get("/api/v1/problems/mine", token=author["token"]).assert_ok()
    assert mine["total"] == 2
    assert {item["id"] for item in mine["items"]} >= {first["id"], second["id"]}
    assert all(item["authorId"] == author["id"] for item in mine["items"])

    drafts = api.get(
        "/api/v1/problems/mine", token=author["token"], params={"status": "DRAFT"}
    ).assert_ok()
    assert {item["id"] for item in drafts["items"]} == {first["id"], second["id"]}
    published = api.get(
        "/api/v1/problems/mine", token=author["token"], params={"status": "PUBLISHED"}
    ).assert_ok()
    assert published["total"] == 0
    api.get(
        "/api/v1/problems/mine", token=author["token"], params={"status": "HIDDEN"}
    ).assert_error(1000, status=400)
