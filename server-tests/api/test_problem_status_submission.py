from __future__ import annotations

import pytest

from support.factories import (
    admin_set_problem_status,
    create_problem,
    register_user,
    replace_testcases,
    submit,
    submit_problem,
    unique,
)


SUBMIT_BODY = {
    "language": "CPP",
    "code": "int main(){return 0;}\n",
}


def _post_submission(server, token: str | None, problem_id: int):
    return server.api().post(
        "/api/v1/submissions",
        token=token,
        json={"problemId": problem_id, **SUBMIT_BODY},
    )


@pytest.mark.api
def test_submission_permissions_across_problem_statuses_and_submit_count(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("substatauthor"))
    other = register_user(review_server, username=unique("substatother"))
    admin = review_server.login_admin()

    problem = create_problem(review_server, author["token"], title=unique("Sub State "))
    pid = problem["id"]
    assert problem["status"] == "DRAFT"

    # No testcase: nobody can submit, even author/admin allowed to access the draft.
    _post_submission(review_server, author["token"], pid).assert_error(3003, status=400)
    _post_submission(review_server, admin, pid).assert_error(3003, status=400)

    replace_testcases(
        review_server, author["token"], pid, [{"input": "1\n", "output": "1\n"}]
    )

    # DRAFT: only author and admin can submit; neither increments submit_count.
    _post_submission(review_server, None, pid).assert_error(1002, status=401)
    _post_submission(review_server, other["token"], pid).assert_error(3002, status=403)
    assert submit(review_server, author["token"], pid)["status"] == "PENDING"
    assert submit(review_server, admin, pid)["status"] == "PENDING"
    detail = api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()
    assert detail["status"] == "DRAFT"
    assert detail["submitCount"] == 0
    assert detail["acceptedCount"] == 0

    # PENDING_REVIEW: author and admin can submit; others still cannot; count stays 0.
    assert submit_problem(review_server, author["token"], pid)["status"] == "PENDING_REVIEW"
    _post_submission(review_server, other["token"], pid).assert_error(3002, status=403)
    assert submit(review_server, author["token"], pid)["status"] == "PENDING"
    assert submit(review_server, admin, pid)["status"] == "PENDING"
    detail = api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()
    assert detail["submitCount"] == 0

    # PUBLISHED: every logged-in user can submit, and only published-state submits count.
    admin_set_problem_status(review_server, admin, pid, "PUBLISHED")
    _post_submission(review_server, None, pid).assert_error(1002, status=401)
    assert submit(review_server, other["token"], pid)["status"] == "PENDING"
    detail = api.get(f"/api/v1/problems/{pid}").assert_ok()
    assert detail["submitCount"] == 1

    # Subsequent published submissions (including by admin) keep counting.
    assert submit(review_server, admin, pid)["status"] == "PENDING"
    assert api.get(f"/api/v1/problems/{pid}").assert_ok()["submitCount"] == 2

    # Moving back to DRAFT stops further counting without touching existing counters.
    api.patch(
        f"/api/v1/problems/{pid}/status",
        token=author["token"],
        json={"status": "DRAFT"},
    ).assert_ok()
    assert submit(review_server, author["token"], pid)["status"] == "PENDING"
    detail = api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()
    assert detail["submitCount"] == 2


@pytest.mark.api
def test_draft_submission_without_testcases_returns_3003_for_manager(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("notestcase"))
    problem = create_problem(default_server, author["token"], title=unique("No Case "))
    for token in (author["token"], default_server.login_admin()):
        _post_submission(default_server, token, problem["id"]).assert_error(3003, status=400)
