from __future__ import annotations

import pytest

from support.factories import (
    admin_ban_user,
    create_problem,
    register_user,
    replace_testcases,
    submit_problem,
    unique,
)


@pytest.mark.api
def test_admin_searches_users_and_manages_status(default_server, admin_token):
    api = default_server.api()
    user = register_user(default_server, username=unique("moduser"), nickname="Mod Nick")

    by_username = api.get(
        "/api/v1/admin/users", token=admin_token, params={"keyword": user["username"]}
    ).assert_ok()
    assert by_username["total"] == 1
    assert by_username["items"][0]["id"] == user["id"]

    by_nickname = api.get(
        "/api/v1/admin/users", token=admin_token, params={"keyword": "Mod Nick"}
    ).assert_ok()
    assert any(item["id"] == user["id"] for item in by_nickname["items"])

    admin_ban_user(default_server, admin_token, user["id"])
    assert default_server.db.scalar(
        "SELECT status FROM users WHERE id = %s", (user["id"],)
    ) == "BANNED"

    api.patch(
        f"/api/v1/admin/users/{user['id']}/status",
        token=admin_token,
        json={"status": "ACTIVE"},
    ).assert_ok()


@pytest.mark.api
def test_admin_reviews_problem_and_can_read_testcases(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("modauthor"))
    problem = create_problem(review_server, author["token"], title=unique("Review "))
    pid = problem["id"]
    assert problem["status"] == "DRAFT"
    replace_testcases(review_server, author["token"], pid, [{"input": "1\n", "output": "1\n"}])
    submitted = submit_problem(review_server, author["token"], pid)
    assert submitted["status"] == "PENDING_REVIEW"
    admin = review_server.login_admin()
    listed = api.get(
        "/api/v1/admin/problems", token=admin, params={"status": "PENDING_REVIEW"}
    ).assert_ok()
    assert any(item["id"] == pid for item in listed["items"])

    api.patch(
        f"/api/v1/admin/problems/{pid}/status", token=admin, json={"status": "PUBLISHED"}
    ).assert_ok()
    assert api.get(f"/api/v1/problems/{pid}").assert_ok()["status"] == "PUBLISHED"

    # The administrator can read testcases without being the author even when not a draft.
    assert len(
        api.get(f"/api/v1/problems/{pid}/testcases", token=admin).assert_ok()
    ) == 1

    api.patch(
        f"/api/v1/admin/problems/{pid}/status", token=admin, json={"status": "DRAFT"}
    ).assert_ok()
    api.get(f"/api/v1/problems/{pid}").assert_error(3002, status=403)
    assert api.get(f"/api/v1/problems/{pid}", token=author["token"]).code == 0

    # Non-admins cannot use the review queue.
    api.get("/api/v1/admin/problems", token=author["token"]).assert_error(1003, status=403)
