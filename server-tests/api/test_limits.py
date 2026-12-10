from __future__ import annotations

import pytest

from support.factories import create_problem, register_user, submit, unique


@pytest.mark.api
def test_testcase_size_and_count_limits(limits_server):
    api = limits_server.api()
    author = register_user(limits_server, username=unique("limit"))
    problem = create_problem(limits_server, author["token"], title=unique("Limits "))
    pid = problem["id"]
    token = author["token"]

    exact = "a" * 64
    first = api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json={"input": exact, "output": exact},
    ).assert_ok()
    assert first["ordinal"] == 1

    api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json={"input": "b" * 65, "output": "ok"},
    ).assert_error(1000, status=400)
    api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json={"input": "ok", "output": "b" * 65},
    ).assert_error(1000, status=400)

    api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json={"input": "b", "output": "b"},
    ).assert_ok()
    api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json={"input": "c", "output": "c"},
    ).assert_error(3005, status=400)

    api.put(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json=[
            {"input": "1", "output": "1"},
            {"input": "2", "output": "2"},
            {"input": "3", "output": "3"},
        ],
    ).assert_error(3005, status=400)


@pytest.mark.api
def test_code_length_limit(limits_server):
    api = limits_server.api()
    author = register_user(limits_server, username=unique("codelimit"))
    problem = create_problem(limits_server, author["token"], title=unique("Code Limit "))
    pid = problem["id"]
    token = author["token"]
    api.put(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json=[{"input": "1\n", "output": "1\n"}],
    ).assert_ok()

    accepted = "x" * 32
    submission = submit(limits_server, token, pid, language="CPP", code=accepted)
    assert submission["status"] == "PENDING"

    api.post(
        "/api/v1/submissions",
        token=token,
        json={"problemId": pid, "language": "CPP", "code": "x" * 33},
    ).assert_error(4003, status=400)
