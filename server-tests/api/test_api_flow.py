from __future__ import annotations

import pytest

from support.factories import register_user, replace_testcases, submit, submit_problem, unique


@pytest.mark.api
def test_full_anonymous_to_pending_submission_flow(default_server):
    api = default_server.api()
    username = unique("flow")
    email = f"{username}@example.com"
    registered = register_user(
        default_server, username=username, email=email, nickname="Flow"
    )
    token = registered["token"]
    author_id = registered["id"]

    assert default_server.db.scalar(
        "SELECT last_login_at FROM users WHERE id = %s", (author_id,)
    ) is not None
    profile = api.get(f"/api/v1/users/by-id/{author_id}").assert_ok()
    assert profile["contributedCount"] == 0

    tag = api.get("/api/v1/meta/tags").assert_ok()[0]
    problem = api.post(
        "/api/v1/problems",
        token=token,
        json={
            "title": "Flow A+B",
            "difficulty": "EASY",
            "problemType": "STANDARD",
            "rating": 800,
            "description": "计算 a+b",
            "inputFormat": "两个整数",
            "outputFormat": "一个整数",
            "timeLimitMs": 2000,
            "memoryLimitMb": 256,
            "tagIds": [tag["id"]],
            "samples": [{"input": "1 2\n", "output": "3\n"}],
        },
    ).assert_ok()
    problem_id = problem["id"]
    assert problem["status"] == "DRAFT"
    assert problem["scopeName"] == "LOCAL"
    assert problem["authorNickname"] == "Flow"

    replace_testcases(
        default_server,
        token,
        problem_id,
        [{"input": "1 2\n", "output": "3\n"}, {"input": "5 7\n", "output": "12\n"}],
    )
    problem = submit_problem(default_server, token, problem_id)
    assert problem["status"] == "PUBLISHED"

    catalog = api.get(
        "/api/v1/catalog", params={"scopeId": problem["scopeId"], "keyword": "Flow A+B"}
    ).assert_ok()
    assert catalog["total"] == 1
    assert catalog["items"][0]["submitCount"] == 0

    assert api.get(f"/api/v1/users/by-id/{author_id}").assert_ok()["contributedCount"] == 1

    submission = submit(
        default_server,
        token,
        problem_id,
        language="CPP",
        code="#include <iostream>\nint main(){long long a,b;std::cin>>a>>b;std::cout<<a+b;}\n",
    )
    assert submission["status"] == "PENDING"
    assert submission["id"] > 0

    public_detail = api.get(f"/api/v1/submissions/{submission['id']}").assert_ok()
    assert public_detail["status"] == "PENDING"
    assert public_detail["code"] == submission["code"]
    assert public_detail["cases"] == []

    author_detail = api.get(
        f"/api/v1/submissions/{submission['id']}", token=token
    ).assert_ok()
    assert author_detail["code"] is not None
    assert author_detail["problemTitle"] == "Flow A+B"

    problem_after = api.get(f"/api/v1/problems/{problem_id}").assert_ok()
    assert problem_after["submitCount"] == 1
    assert problem_after["acceptedCount"] == 0

    # No local worker exists; without an agent the submission stays PENDING.
    assert api.get(f"/api/v1/submissions/{submission['id']}").assert_ok()["status"] == "PENDING"

    # The retired GET /problems list endpoint is not exposed.
    retired = api.get("/api/v1/problems", token=token)
    assert retired.status_code == 405
    assert retired.code == 1000
