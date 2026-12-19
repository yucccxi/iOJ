from __future__ import annotations

import pytest

from support.factories import (
    create_problem,
    register_user,
    replace_testcases,
    set_problem_status,
    submit_problem,
    unique,
)

INTERACTOR_SOURCE = "int main() { return 0; }\n"


def _problem_body(title: str, *, problem_type="STANDARD", **overrides):
    body = {
        "title": title,
        "difficulty": "EASY",
        "problemType": problem_type,
        "description": "x",
        "timeLimitMs": 1000,
        "memoryLimitMb": 256,
    }
    body.update(overrides)
    return body


@pytest.mark.api
def test_problem_type_is_required_and_returned_in_detail(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("ptype"))
    token = author["token"]
    title = unique("PType ")

    missing = _problem_body(title)
    missing.pop("problemType")
    api.post("/api/v1/problems", token=token, json=missing).assert_error(1001, status=400)
    api.post("/api/v1/problems", token=token, json=_problem_body(title, problem_type=None)).assert_error(
        1001, status=400
    )
    api.post("/api/v1/problems", token=token, json=_problem_body(title, problem_type="OTHER")).assert_error(
        1000, status=400
    )

    standard = api.post(
        "/api/v1/problems", token=token, json=_problem_body(title, problem_type="STANDARD")
    ).assert_ok()
    assert standard["problemType"] == "STANDARD"
    assert standard["hasChecker"] is False
    assert standard["hasInteractor"] is False

    interactive = api.post(
        "/api/v1/problems",
        token=token,
        json=_problem_body(unique("PType Int "), problem_type="INTERACTIVE"),
    ).assert_ok()
    assert interactive["problemType"] == "INTERACTIVE"
    assert interactive["hasChecker"] is False
    assert interactive["hasInteractor"] is False

    pid = standard["id"]
    update_body = _problem_body("updated title", problem_type="STANDARD")
    without_type = dict(update_body)
    without_type.pop("problemType")
    api.put(f"/api/v1/problems/{pid}", token=token, json=without_type).assert_error(
        1001, status=400
    )
    api.put(
        f"/api/v1/problems/{pid}", token=token, json=_problem_body("updated", problem_type=None)
    ).assert_error(1001, status=400)
    api.put(
        f"/api/v1/problems/{pid}", token=token, json=_problem_body("updated", problem_type="BAD")
    ).assert_error(1000, status=400)

    switched = api.put(
        f"/api/v1/problems/{pid}",
        token=token,
        json=_problem_body("interactive now", problem_type="INTERACTIVE"),
    ).assert_ok()
    assert switched["problemType"] == "INTERACTIVE"
    assert api.get(f"/api/v1/problems/{pid}", token=token).assert_ok()["problemType"] == (
        "INTERACTIVE"
    )

    # Updating the statement/type does not clear the interactor source.
    api.put(
        f"/api/v1/problems/{pid}/interactor",
        token=token,
        json={"code": INTERACTOR_SOURCE},
    ).assert_ok()
    unchanged = api.put(
        f"/api/v1/problems/{pid}",
        token=token,
        json=_problem_body("interactive statement v2", problem_type="INTERACTIVE"),
    ).assert_ok()
    assert unchanged["hasInteractor"] is True
    assert api.get(f"/api/v1/problems/{pid}/interactor", token=token).assert_ok()[
        "code"
    ] == INTERACTOR_SOURCE


@pytest.mark.api
def test_interactor_endpoint_permissions_validation_and_draft_lock(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("iperm"))
    other = register_user(default_server, username=unique("iother"))
    admin = default_server.login_admin()
    problem = create_problem(
        default_server, author["token"], title=unique("Int Perm "), problem_type="INTERACTIVE"
    )
    pid = problem["id"]

    assert api.get(f"/api/v1/problems/{pid}/interactor", token=author["token"]).assert_ok() == {
        "code": ""
    }
    assert api.get(f"/api/v1/problems/{pid}/interactor", token=admin).assert_ok()["code"] == ""
    api.get(f"/api/v1/problems/{pid}/interactor").assert_error(1002, status=401)
    api.get(f"/api/v1/problems/{pid}/interactor", token=other["token"]).assert_error(
        1003, status=403
    )
    api.put(
        f"/api/v1/problems/{pid}/interactor",
        token=other["token"],
        json={"code": INTERACTOR_SOURCE},
    ).assert_error(1003, status=403)
    api.put(
        f"/api/v1/problems/{pid}/interactor",
        json={"code": INTERACTOR_SOURCE},
    ).assert_error(1002, status=401)

    api.put(
        f"/api/v1/problems/{pid}/interactor",
        token=author["token"],
        json={"code": INTERACTOR_SOURCE},
    ).assert_ok()
    assert api.get(f"/api/v1/problems/{pid}/interactor", token=author["token"]).assert_ok() == {
        "code": INTERACTOR_SOURCE
    }
    detail = api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()
    assert detail["hasInteractor"] is True
    assert "interactorCode" not in detail
    assert "code" not in detail
    assert "interactor_code" not in detail

    # Blank/null/missing all clear; no source is returned as empty string.
    for body in ({"code": "   \n"}, {"code": None}, {"code": ""}, {}):
        api.put(f"/api/v1/problems/{pid}/interactor", token=author["token"], json=body).assert_ok()
        assert api.get(f"/api/v1/problems/{pid}/interactor", token=author["token"]).assert_ok()[
            "code"
        ] == ""
        assert api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()[
            "hasInteractor"
        ] is False

    # Exactly 65536 chars is accepted; larger and malformed JSON are rejected.
    max_source = " " * 65535 + "x"
    api.put(
        f"/api/v1/problems/{pid}/interactor",
        token=author["token"],
        json={"code": max_source},
    ).assert_ok()
    assert len(
        api.get(f"/api/v1/problems/{pid}/interactor", token=author["token"]).assert_ok()["code"]
    ) == 65536
    too_long = "x" * 65537
    api.put(
        f"/api/v1/problems/{pid}/interactor",
        token=author["token"],
        json={"code": too_long},
    ).assert_error(1001, status=400)
    api.put(
        f"/api/v1/problems/{pid}/interactor",
        token=author["token"],
        content=b"{bad json",
        headers={"Content-Type": "application/json"},
    ).assert_error(1000, status=400)
    api.put(
        "/api/v1/problems/999999999/interactor",
        token=author["token"],
        json={"code": INTERACTOR_SOURCE},
    ).assert_error(3001, status=404)
    api.get("/api/v1/problems/999999999/interactor", token=author["token"]).assert_error(
        3001, status=404
    )

    # Non-draft is read-only for the source but still readable by author/admin.
    api.put(
        f"/api/v1/problems/{pid}/interactor",
        token=author["token"],
        json={"code": INTERACTOR_SOURCE},
    ).assert_ok()
    replace_testcases(default_server, author["token"], pid, [{"input": "1 2\n", "output": "ac\n"}])
    set_problem_status(default_server, author["token"], pid, "PENDING_REVIEW")
    assert api.get(f"/api/v1/problems/{pid}/interactor", token=author["token"]).assert_ok()[
        "code"
    ] == INTERACTOR_SOURCE
    assert api.get(f"/api/v1/problems/{pid}/interactor", token=admin).assert_ok()[
        "code"
    ] == INTERACTOR_SOURCE
    for token in (author["token"], admin):
        api.put(
            f"/api/v1/problems/{pid}/interactor",
            token=token,
            json={"code": "int main(){return 1;}\n"},
        ).assert_error(3006, status=409)
        api.put(
            f"/api/v1/problems/{pid}/interactor", token=token, json={"code": ""}
        ).assert_error(3006, status=409)


@pytest.mark.api
def test_problem_type_and_checker_interactor_mutual_exclusion(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("imutex"))
    token = author["token"]
    checker = "int main() { return 0; }\n"
    interactor = INTERACTOR_SOURCE

    standard = create_problem(
        default_server, token, title=unique("Mutex Std "), problem_type="STANDARD"
    )
    pid = standard["id"]

    # Non-empty interactor under STANDARD is rejected; clearing is allowed.
    api.put(
        f"/api/v1/problems/{pid}/interactor", token=token, json={"code": interactor}
    ).assert_error(1005, status=409)
    api.put(f"/api/v1/problems/{pid}/interactor", token=token, json={"code": ""}).assert_ok()
    api.put(f"/api/v1/problems/{pid}/checker", token=token, json={"code": checker}).assert_ok()
    assert api.get(f"/api/v1/problems/{pid}", token=token).assert_ok()["hasChecker"] is True

    body = _problem_body("switch to interactive", problem_type="INTERACTIVE")
    api.put(f"/api/v1/problems/{pid}", token=token, json=body).assert_error(1005, status=409)
    # The rejected type switch must not modify checker source or type.
    assert api.get(f"/api/v1/problems/{pid}", token=token).assert_ok()["problemType"] == (
        "STANDARD"
    )
    assert api.get(f"/api/v1/problems/{pid}/checker", token=token).assert_ok()["code"] == checker

    api.put(f"/api/v1/problems/{pid}/checker", token=token, json={"code": ""}).assert_ok()
    switched = api.put(f"/api/v1/problems/{pid}", token=token, json=body).assert_ok()
    assert switched["problemType"] == "INTERACTIVE"
    assert switched["hasChecker"] is False

    # Interactive problems cannot upload checkers; clearing remains allowed.
    api.put(
        f"/api/v1/problems/{pid}/interactor", token=token, json={"code": interactor}
    ).assert_ok()
    api.put(f"/api/v1/problems/{pid}/checker", token=token, json={"code": checker}).assert_error(
        1005, status=409
    )
    api.put(f"/api/v1/problems/{pid}/checker", token=token, json={"code": ""}).assert_ok()
    assert api.get(f"/api/v1/problems/{pid}/checker", token=token).assert_ok()["code"] == ""
    assert api.get(f"/api/v1/problems/{pid}", token=token).assert_ok()["hasChecker"] is False

    # Switching back to STANDARD is rejected while interactor source is non-empty.
    api.put(
        f"/api/v1/problems/{pid}",
        token=token,
        json=_problem_body("switch back", problem_type="STANDARD"),
    ).assert_error(1005, status=409)
    assert api.get(f"/api/v1/problems/{pid}", token=token).assert_ok()["problemType"] == (
        "INTERACTIVE"
    )
    api.put(f"/api/v1/problems/{pid}/interactor", token=token, json={"code": ""}).assert_ok()
    back = api.put(
        f"/api/v1/problems/{pid}",
        token=token,
        json=_problem_body("switch back", problem_type="STANDARD"),
    ).assert_ok()
    assert back["problemType"] == "STANDARD"
    assert back["hasInteractor"] is False


@pytest.mark.api
def test_interactive_publish_and_submit_require_interactor(default_server, review_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("ipub"))
    admin = default_server.login_admin()
    problem = create_problem(
        default_server, author["token"], title=unique("Int Pub "), problem_type="INTERACTIVE"
    )
    pid = problem["id"]

    # No testcase yet: 3003 wins over 3007.
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "PENDING_REVIEW"},
    ).assert_error(3003, status=400)
    api.patch(
        f"/api/v1/admin/problems/{pid}/status",
        token=admin,
        json={"status": "PUBLISHED"},
    ).assert_error(3003, status=400)

    replace_testcases(default_server, author["token"], pid, [{"input": "1 2\n", "output": "ac\n"}])
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "PENDING_REVIEW"},
    ).assert_error(3007, status=400)
    api.patch(
        f"/api/v1/admin/problems/{pid}/status",
        token=admin,
        json={"status": "PUBLISHED"},
    ).assert_error(3007, status=400)

    # Whitespace-only interactor still counts as missing.
    api.put(
        f"/api/v1/problems/{pid}/interactor", token=author["token"], json={"code": " \n\t"}
    ).assert_ok()
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "PENDING_REVIEW"},
    ).assert_error(3007, status=400)

    api.put(
        f"/api/v1/problems/{pid}/interactor",
        token=author["token"],
        json={"code": INTERACTOR_SOURCE},
    ).assert_ok()
    published = api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "PENDING_REVIEW"},
    ).assert_ok()
    assert published["status"] == "PUBLISHED"

    # Standard problems remain publishable without any source.
    review_author = register_user(review_server, username=unique("ipubrev"))
    std = create_problem(
        review_server, review_author["token"], title=unique("Std Rev "), problem_type="STANDARD"
    )
    replace_testcases(review_server, review_author["token"], std["id"], [{"input": "1\n", "output": "1\n"}])
    submitted = submit_problem(review_server, review_author["token"], std["id"])
    assert submitted["status"] == "PENDING_REVIEW"

    # Administrator publish path enforces interactor only for INTERACTIVE problems.
    int_problem = create_problem(
        review_server, review_author["token"], title=unique("Int Rev "), problem_type="INTERACTIVE"
    )
    replace_testcases(
        review_server, review_author["token"], int_problem["id"], [{"input": "1\n", "output": "x\n"}]
    )
    review_admin = review_server.login_admin()
    review_server.api().patch(
        f"/api/v1/admin/problems/{int_problem['id']}/status",
        token=review_admin,
        json={"status": "PUBLISHED"},
    ).assert_error(3007, status=400)
    review_server.api().put(
        f"/api/v1/problems/{int_problem['id']}/interactor",
        token=review_author["token"],
        json={"code": INTERACTOR_SOURCE},
    ).assert_ok()
    review_server.api().patch(
        f"/api/v1/admin/problems/{int_problem['id']}/status",
        token=review_admin,
        json={"status": "PUBLISHED"},
    ).assert_ok()
    assert review_server.api().get(f"/api/v1/problems/{int_problem['id']}").assert_ok()[
        "status"
    ] == "PUBLISHED"
