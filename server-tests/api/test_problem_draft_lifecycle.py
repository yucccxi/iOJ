from __future__ import annotations

import pytest

from support.factories import (
    admin_set_problem_status,
    create_problem,
    create_problem_with_case,
    register_user,
    replace_testcases,
    set_problem_status,
    submit_problem,
    unique,
)
from support.testcase_archive import make_testcases_archive, upload_archive


def _add_case(server, token: str, problem_id: int, input_text: str = "1\n", output_text: str = "1\n"):
    return replace_testcases(
        server, token, problem_id, [{"input": input_text, "output": output_text}]
    )


@pytest.mark.api
def test_create_always_starts_as_draft_and_is_not_public(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("draftauthor"))
    other = register_user(default_server, username=unique("draftother"))
    admin = default_server.login_admin()

    title = unique("Draft Start ")
    problem = create_problem(default_server, author["token"], title=title)
    pid = problem["id"]
    assert problem["status"] == "DRAFT"
    assert problem["submitCount"] == 0
    assert problem["acceptedCount"] == 0

    api.get(f"/api/v1/problems/{pid}").assert_error(3002, status=403)
    api.get(f"/api/v1/problems/{pid}", token=other["token"]).assert_error(3002, status=403)
    assert api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()["status"] == "DRAFT"
    assert api.get(f"/api/v1/problems/{pid}", token=admin).assert_ok()["status"] == "DRAFT"

    catalog = api.get("/api/v1/catalog", params={"keyword": title}).assert_ok()
    assert catalog["total"] == 0

    mine = api.get("/api/v1/problems/mine", token=author["token"]).assert_ok()
    assert any(item["id"] == pid and item["status"] == "DRAFT" for item in mine["items"])
    drafts = api.get(
        "/api/v1/problems/mine", token=author["token"], params={"status": "DRAFT"}
    ).assert_ok()
    assert any(item["id"] == pid for item in drafts["items"])
    pending = api.get(
        "/api/v1/problems/mine", token=author["token"], params={"status": "PENDING_REVIEW"}
    ).assert_ok()
    assert pending["total"] == 0

    # Administrators' new problems are drafts as well.
    admin_title = unique("Admin Draft ")
    admin_problem = create_problem(default_server, admin, title=admin_title)
    assert admin_problem["status"] == "DRAFT"
    api.get(f"/api/v1/problems/{admin_problem['id']}").assert_error(3002, status=403)
    assert (
        api.get("/api/v1/catalog", params={"keyword": admin_title}).assert_ok()["total"]
        == 0
    )


@pytest.mark.api
def test_author_status_transitions_when_auto_publish_is_disabled(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("revstatauthor"))
    other = register_user(review_server, username=unique("revstatother"))
    admin = review_server.login_admin()
    problem = create_problem(review_server, author["token"], title=unique("Review State "))
    pid = problem["id"]
    assert problem["status"] == "DRAFT"

    # A draft without testcases cannot be submitted for review.
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "PENDING_REVIEW"},
    ).assert_error(3003, status=400)

    _add_case(review_server, author["token"], pid)
    submitted = set_problem_status(review_server, author["token"], pid, "PENDING_REVIEW")
    assert submitted["status"] == "PENDING_REVIEW"

    # Only DRAFT can be submitted again; non-draft edits and submissions are rejected.
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "PENDING_REVIEW"},
    ).assert_error(3006, status=409)
    assert api.get(f"/api/v1/problems/{pid}").assert_error(3002, status=403)
    assert api.get(f"/api/v1/problems/{pid}", token=other["token"]).assert_error(
        3002, status=403
    )
    assert api.get(f"/api/v1/problems/{pid}", token=admin).assert_ok()["status"] == "PENDING_REVIEW"

    # Invalid author targets and malformed bodies.
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "PUBLISHED"},
    ).assert_error(1000, status=400)
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "HIDDEN"},
    ).assert_error(1000, status=400)
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": None},
    ).assert_error(1001, status=400)

    # Author ownership is required for the author endpoint, even for administrators.
    for token in (other["token"], admin):
        api.patch(
            f"/api/v1/problems/{pid}/status",
            token=token,
            json={"status": "DRAFT"},
        ).assert_error(1003, status=403)
    api.patch(f"/api/v1/problems/{pid}/status", json={"status": "DRAFT"}).assert_error(
        1002, status=401
    )
    api.patch(
        "/api/v1/problems/999999999/status",
        token=author["token"],
        json={"status": "DRAFT"},
    ).assert_error(3001, status=404)

    # Author can always move back to DRAFT, and the operation is idempotent.
    drafted = set_problem_status(review_server, author["token"], pid, "DRAFT")
    assert drafted["status"] == "DRAFT"
    assert set_problem_status(review_server, author["token"], pid, "DRAFT")["status"] == "DRAFT"
    assert set_problem_status(review_server, author["token"], pid, "PENDING_REVIEW")[
        "status"
    ] == "PENDING_REVIEW"

    # An administrator as author still goes through review when auto-publish is off.
    admin_problem = create_problem(
        review_server, admin, title=unique("Admin Review ")
    )
    assert admin_problem["status"] == "DRAFT"
    _add_case(review_server, admin, admin_problem["id"])
    admin_submitted = set_problem_status(
        review_server, admin, admin_problem["id"], "PENDING_REVIEW"
    )
    assert admin_submitted["status"] == "PENDING_REVIEW"
    admin_set_problem_status(review_server, admin, admin_problem["id"], "PUBLISHED")
    assert api.get(f"/api/v1/problems/{admin_problem['id']}").assert_ok()["status"] == "PUBLISHED"


@pytest.mark.api
def test_author_submit_publishes_directly_when_auto_publish_is_enabled(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("autoauthor"))
    problem = create_problem(default_server, author["token"], title=unique("Auto Publish "))
    pid = problem["id"]
    _add_case(default_server, author["token"], pid)

    submitted = set_problem_status(default_server, author["token"], pid, "PENDING_REVIEW")
    assert submitted["status"] == "PUBLISHED"
    assert api.get(f"/api/v1/problems/{pid}").assert_ok()["status"] == "PUBLISHED"
    assert api.get("/api/v1/catalog", params={"keyword": problem["title"]}).assert_ok()[
        "total"
    ] == 1

    # Turning a published problem back to draft removes it from public queries immediately.
    drafted = set_problem_status(default_server, author["token"], pid, "DRAFT")
    assert drafted["status"] == "DRAFT"
    api.get(f"/api/v1/problems/{pid}").assert_error(3002, status=403)
    assert api.get("/api/v1/catalog", params={"keyword": problem["title"]}).assert_ok()[
        "total"
    ] == 0

    # Resubmitting goes straight back to PUBLISHED under auto-publish.
    resubmitted = set_problem_status(default_server, author["token"], pid, "PENDING_REVIEW")
    assert resubmitted["status"] == "PUBLISHED"
    assert api.get(f"/api/v1/problems/{pid}").assert_ok()["status"] == "PUBLISHED"


@pytest.mark.api
def test_admin_status_endpoint_allows_any_state_and_validates_publish(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("adminstatauthor"))
    admin = review_server.login_admin()

    empty = create_problem(review_server, author["token"], title=unique("Empty Publish "))
    api.patch(
        f"/api/v1/admin/problems/{empty['id']}/status",
        token=admin,
        json={"status": "PUBLISHED"},
    ).assert_error(3003, status=400)

    problem = create_problem(review_server, author["token"], title=unique("Admin State "))
    pid = problem["id"]
    _add_case(review_server, author["token"], pid)

    # Admin can publish straight from DRAFT; every remaining status is accepted from any state.
    for status in ("PUBLISHED", "DRAFT", "PENDING_REVIEW", "PUBLISHED", "DRAFT", "PENDING_REVIEW"):
        api.patch(
            f"/api/v1/admin/problems/{pid}/status",
            token=admin,
            json={"status": status},
        ).assert_ok()
        assert (
            api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()["status"]
            == status
        )

    api.patch(
        f"/api/v1/admin/problems/{pid}/status",
        token=admin,
        json={"status": "PUBLISHED"},
    ).assert_ok()
    assert api.get(f"/api/v1/problems/{pid}").assert_ok()["status"] == "PUBLISHED"

    for invalid in ("HIDDEN", "UNKNOWN"):
        api.patch(
            f"/api/v1/admin/problems/{pid}/status",
            token=admin,
            json={"status": invalid},
        ).assert_error(1000, status=400)
    api.patch(
        f"/api/v1/admin/problems/{pid}/status",
        token=admin,
        json={"status": None},
    ).assert_error(1001, status=400)
    api.patch(
        "/api/v1/admin/problems/999999999/status",
        token=admin,
        json={"status": "PUBLISHED"},
    ).assert_error(3001, status=404)

    # Admin list and mine status filters accept only the three remaining states.
    prefix = unique("Filter ")
    filtered = create_problem(review_server, author["token"], title=prefix + "draft")
    api.get(
        "/api/v1/admin/problems",
        token=admin,
        params={"keyword": filtered["title"], "status": "DRAFT"},
    ).assert_ok()
    api.get(
        "/api/v1/admin/problems", token=admin, params={"status": "HIDDEN"}
    ).assert_error(1000, status=400)
    api.get(
        "/api/v1/problems/mine",
        token=author["token"],
        params={"status": "HIDDEN"},
    ).assert_error(1000, status=400)


@pytest.mark.api
def test_mine_status_filter_and_keyword_intersection(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("minefilterauthor"))
    admin = review_server.login_admin()
    prefix = unique("Mine Filter ")

    draft = create_problem(review_server, author["token"], title=prefix + "one draft")
    pending = create_problem(review_server, author["token"], title=prefix + "two pending")
    _add_case(review_server, author["token"], pending["id"])
    submit_problem(review_server, author["token"], pending["id"])

    published = create_problem(review_server, author["token"], title=prefix + "three published")
    _add_case(review_server, author["token"], published["id"])
    submit_problem(review_server, author["token"], published["id"])
    admin_set_problem_status(review_server, admin, published["id"], "PUBLISHED")

    mine = api.get(
        "/api/v1/problems/mine", token=author["token"], params={"keyword": prefix}
    ).assert_ok()
    assert mine["total"] == 3
    assert {item["id"] for item in mine["items"]} == {
        draft["id"],
        pending["id"],
        published["id"],
    }

    expectations = {
        "DRAFT": {draft["id"]},
        "PENDING_REVIEW": {pending["id"]},
        "PUBLISHED": {published["id"]},
    }
    for status, expected_ids in expectations.items():
        page = api.get(
            "/api/v1/problems/mine",
            token=author["token"],
            params={"keyword": prefix, "status": status},
        ).assert_ok()
        assert page["total"] == 1
        assert {item["id"] for item in page["items"]} == expected_ids

    intersection = api.get(
        "/api/v1/problems/mine",
        token=author["token"],
        params={"keyword": "draft", "status": "DRAFT"},
    ).assert_ok()
    assert {item["id"] for item in intersection["items"] if item["title"].startswith(prefix)} == {
        draft["id"]
    }


@pytest.mark.api
def test_only_draft_can_be_modified_through_all_write_endpoints(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("editdraftauthor"))
    other = register_user(default_server, username=unique("editdraftother"))
    admin = default_server.login_admin()
    problem = create_problem_with_case(default_server, author["token"], title=unique("Edit "))
    pid = problem["id"]
    assert problem["status"] == "PUBLISHED"
    testcases = api.get(f"/api/v1/problems/{pid}/testcases", token=author["token"]).assert_ok()
    testcase_id = testcases[0]["id"]

    update_body = {
        "title": "should not apply",
        "difficulty": "EASY",
        "problemType": "STANDARD",
        "description": "update rejected outside draft",
    }
    one_case = [{"input": "9\n", "output": "9\n"}]
    archive = make_testcases_archive([{"input": "9\n", "output": "9\n"}])

    # Author and admin write attempts all fail with 409 + 3006 outside DRAFT.
    for token in (author["token"], admin):
        api.put(f"/api/v1/problems/{pid}", token=token, json=update_body).assert_error(
            3006, status=409
        )
        api.delete(f"/api/v1/problems/{pid}", token=token).assert_error(3006, status=409)
        api.post(
            f"/api/v1/problems/{pid}/testcases",
            token=token,
            json={"input": "1\n", "output": "1\n"},
        ).assert_error(3006, status=409)
        api.put(
            f"/api/v1/problems/{pid}/testcases", token=token, json=one_case
        ).assert_error(3006, status=409)
        api.delete(
            f"/api/v1/problems/{pid}/testcases/{testcase_id}", token=token
        ).assert_error(3006, status=409)
        api.put(
            f"/api/v1/problems/{pid}/checker",
            token=token,
            json={"code": "int main() { return 0; }\n"},
        ).assert_error(3006, status=409)
        upload_archive(default_server, token, "POST", pid, archive).assert_error(
            3006, status=409
        )
        upload_archive(default_server, token, "PUT", pid, archive).assert_error(
            3006, status=409
        )

    # Non-authors are rejected for permissions before the state check.
    api.put(
        f"/api/v1/problems/{pid}", token=other["token"], json=update_body
    ).assert_error(1003, status=403)
    api.delete(f"/api/v1/problems/{pid}", token=other["token"]).assert_error(
        1003, status=403
    )
    api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=other["token"],
        json={"input": "1\n", "output": "1\n"},
    ).assert_error(1003, status=403)
    upload_archive(default_server, other["token"], "PUT", pid, archive).assert_error(
        1003, status=403
    )

    # Read-only endpoints remain available outside DRAFT for author and admin.
    assert len(api.get(f"/api/v1/problems/{pid}/testcases", token=author["token"]).assert_ok()) == 1
    assert (
        api.get(
            f"/api/v1/problems/{pid}/testcases/{testcase_id}", token=author["token"]
        ).assert_ok()["input"]
        == "1 2\n"
    )
    assert api.get(f"/api/v1/problems/{pid}/checker", token=admin).assert_ok()["code"] == ""
    assert api.get(f"/api/v1/problems/{pid}").assert_ok()["title"] == problem["title"]

    # Moving back to DRAFT unlocks every write endpoint again.
    set_problem_status(default_server, author["token"], pid, "DRAFT")
    updated = api.put(
        f"/api/v1/problems/{pid}", token=author["token"], json=update_body
    ).assert_ok()
    assert updated["title"] == update_body["title"]
    api.put(
        f"/api/v1/problems/{pid}/testcases", token=author["token"], json=one_case
    ).assert_ok()
    added = api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=author["token"],
        json={"input": "2\n", "output": "2\n"},
    ).assert_ok()
    assert added["ordinal"] == 2
    api.put(
        f"/api/v1/problems/{pid}/checker",
        token=author["token"],
        json={"code": "int main() { return 0; }\n"},
    ).assert_ok()
    upload_archive(default_server, author["token"], "POST", pid, archive).assert_ok()
    upload_archive(default_server, author["token"], "PUT", pid, archive).assert_ok()
    remaining = api.get(f"/api/v1/problems/{pid}/testcases", token=author["token"]).assert_ok()
    assert len(remaining) == 1
    api.delete(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()
    api.get(f"/api/v1/problems/{pid}").assert_error(3001, status=404)

    # Missing problems return 3001 for writes.
    api.put(
        "/api/v1/problems/999999999",
        token=author["token"],
        json=update_body,
    ).assert_error(3001, status=404)
    api.delete("/api/v1/problems/999999999", token=author["token"]).assert_error(
        3001, status=404
    )


@pytest.mark.api
def test_pending_review_problem_is_read_only_until_drafted(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("pendingedit"))
    problem = create_problem_with_case(review_server, author["token"], title=unique("Pending Edit "))
    pid = problem["id"]
    assert problem["status"] == "PENDING_REVIEW"
    testcases = api.get(f"/api/v1/problems/{pid}/testcases", token=author["token"]).assert_ok()

    api.put(
        f"/api/v1/problems/{pid}",
        token=author["token"],
        json={"title": "x", "difficulty": "EASY", "problemType": "STANDARD", "description": "x"},
    ).assert_error(3006, status=409)
    api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=author["token"],
        json={"input": "1\n", "output": "1\n"},
    ).assert_error(3006, status=409)
    api.delete(
        f"/api/v1/problems/{pid}/testcases/{testcases[0]['id']}", token=author["token"]
    ).assert_error(3006, status=409)
    api.put(
        f"/api/v1/problems/{pid}/checker",
        token=author["token"],
        json={"code": "int main(){return 0;}\n"},
    ).assert_error(3006, status=409)
    api.delete(f"/api/v1/problems/{pid}", token=author["token"]).assert_error(
        3006, status=409
    )
    testcase = api.get(
        f"/api/v1/problems/{pid}/testcases/{testcases[0]['id']}", token=author["token"]
    ).assert_ok()
    assert testcase["input"] == "1 2\n"

    set_problem_status(review_server, author["token"], pid, "DRAFT")
    api.put(
        f"/api/v1/problems/{pid}",
        token=author["token"],
        json={"title": "after draft", "difficulty": "EASY", "problemType": "STANDARD", "description": "ok"},
    ).assert_ok()
