from __future__ import annotations

import re
import time

import pytest

from support.factories import (
    admin_set_role,
    create_problem,
    create_problem_with_case,
    register_user,
    submit,
    unique,
)

RATE_LIMIT_MESSAGE = re.compile(r"提交过于频繁，请 (\d+) 秒后再试")
DEFAULT_CODE = "#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<'\\n';}\n"


def _submission_body(problem_id: int, *, language: str = "CPP", code: str = DEFAULT_CODE) -> dict:
    return {"problemId": problem_id, "language": language, "code": code}


def _count_submissions(server, user_id: int, problem_id: int) -> int:
    assert server.db is not None
    return int(
        server.db.scalar(
            "SELECT COUNT(*) FROM submissions WHERE user_id = %s AND problem_id = %s",
            (user_id, problem_id),
        )
    )


def _assert_rate_limited(response) -> int:
    response.assert_error(1006, status=429)
    assert response.data is None
    match = RATE_LIMIT_MESSAGE.fullmatch(response.message or "")
    assert match is not None, response.describe()
    wait_seconds = int(match.group(1))
    assert wait_seconds >= 1
    assert wait_seconds <= 2, response.describe()
    return wait_seconds


@pytest.mark.api
def test_submission_min_interval_rejects_and_recovers(submission_rate_limit_server):
    server = submission_rate_limit_server
    api = server.api()
    author = register_user(server, username=unique("rl_author"))
    submitter = register_user(server, username=unique("rl_user"))
    problem = create_problem_with_case(server, author["token"], title=unique("RateLimit "))
    problem_id = problem["id"]
    token = submitter["token"]

    first = submit(server, token, problem_id)
    assert first["status"] == "PENDING"
    count_before = _count_submissions(server, submitter["id"], problem_id)
    submit_count_before = api.get(f"/api/v1/problems/{problem_id}").assert_ok()[
        "submitCount"
    ]
    first_accepted_at = time.monotonic()

    rejected = api.post(
        "/api/v1/submissions", token=token, json=_submission_body(problem_id)
    )
    _assert_rate_limited(rejected)
    assert _count_submissions(server, submitter["id"], problem_id) == count_before
    assert api.get(f"/api/v1/problems/{problem_id}").assert_ok()[
        "submitCount"
    ] == submit_count_before

    # A rejected retry must not extend the cooldown. Retry again part-way through, then wait
    # only until two seconds after the original accepted submission.
    time.sleep(max(0.0, first_accepted_at + 0.6 - time.monotonic()))
    _assert_rate_limited(
        api.post(
            "/api/v1/submissions", token=token, json=_submission_body(problem_id)
        )
    )
    assert _count_submissions(server, submitter["id"], problem_id) == count_before

    time.sleep(max(0.0, first_accepted_at + 2.3 - time.monotonic()))
    recovered = submit(server, token, problem_id)
    assert recovered["id"] != first["id"]
    assert _count_submissions(server, submitter["id"], problem_id) == count_before + 1


@pytest.mark.api
def test_submission_rate_limit_is_per_user_and_admin_exempt(submission_rate_limit_server):
    server = submission_rate_limit_server
    api = server.api()
    author = register_user(server, username=unique("rl_iso_author"))
    user_a = register_user(server, username=unique("rl_iso_a"))
    user_b = register_user(server, username=unique("rl_iso_b"))
    problem = create_problem_with_case(server, author["token"], title=unique("Iso "))
    problem_id = problem["id"]

    submit(server, user_a["token"], problem_id)
    _assert_rate_limited(
        api.post(
            "/api/v1/submissions",
            token=user_a["token"],
            json=_submission_body(problem_id),
        )
    )
    # User B has an independent cooldown.
    submit(server, user_b["token"], problem_id)

    # The administrator is exempt and leaves no cooldown state behind.
    admin_token = server.login_admin()
    for _ in range(3):
        submit(server, admin_token, problem_id)

    promoted = register_user(server, username=unique("rl_promoted"))
    admin_set_role(server, admin_token, promoted["id"], "ADMIN")
    submit(server, promoted["token"], problem_id)
    submit(server, promoted["token"], problem_id)
    admin_set_role(server, admin_token, promoted["id"], "USER")
    # The admin submissions did not record a timestamp for this user, so the first request
    # after demotion is accepted and the next one hits the normal cooldown.
    submit(server, promoted["token"], problem_id)
    _assert_rate_limited(
        api.post(
            "/api/v1/submissions",
            token=promoted["token"],
            json=_submission_body(problem_id),
        )
    )


@pytest.mark.api
def test_validation_failures_do_not_count_or_refresh_interval(submission_rate_limit_server):
    server = submission_rate_limit_server
    api = server.api()
    author = register_user(server, username=unique("rl_val_author"))
    submitter = register_user(server, username=unique("rl_val_user"))
    problem = create_problem_with_case(server, author["token"], title=unique("Val "))
    problem_id = problem["id"]
    token = submitter["token"]

    # Several validation failures in a row must not consume the submission interval.
    api.post(
        "/api/v1/submissions",
        token=token,
        json=_submission_body(999_999_999),
    ).assert_error(3001, status=404)
    api.post(
        "/api/v1/submissions",
        token=token,
        json=_submission_body(problem_id, code=""),
    ).assert_error(1001, status=400)
    api.post(
        "/api/v1/submissions",
        token=token,
        json={"problemId": problem_id, "language": "RUST", "code": "fn main(){}"},
    ).assert_error(1000, status=400)
    empty_problem = create_problem(server, author["token"], title=unique("NoCase "))
    api.post(
        "/api/v1/submissions",
        token=author["token"],
        json=_submission_body(empty_problem["id"]),
    ).assert_error(3003, status=400)

    accepted = submit(server, token, problem_id)
    accepted_at = time.monotonic()

    # A validation failure after an accepted submission must not refresh its cooldown.
    time.sleep(max(0.0, accepted_at + 0.8 - time.monotonic()))
    api.post(
        "/api/v1/submissions",
        token=token,
        json=_submission_body(999_999_999),
    ).assert_error(3001, status=404)

    time.sleep(max(0.0, accepted_at + 2.3 - time.monotonic()))
    second = submit(server, token, problem_id)
    assert second["id"] != accepted["id"]
    assert _count_submissions(server, submitter["id"], problem_id) == 2


@pytest.mark.api
def test_submission_rate_limit_disabled(default_server):
    server = default_server
    api = server.api()
    author = register_user(server, username=unique("rl_off_author"))
    submitter = register_user(server, username=unique("rl_off_user"))
    problem = create_problem_with_case(server, author["token"], title=unique("Off "))
    problem_id = problem["id"]

    first = submit(server, submitter["token"], problem_id)
    second = api.post(
        "/api/v1/submissions",
        token=submitter["token"],
        json=_submission_body(problem_id),
    ).assert_ok()
    assert second["id"] != first["id"]
    assert _count_submissions(server, submitter["id"], problem_id) == 2
