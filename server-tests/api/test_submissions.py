from __future__ import annotations

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)


@pytest.mark.api
def test_submission_detail_is_public_for_all_identities(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("subauthor"), nickname="Author")
    submitter = register_user(default_server, username=unique("submitter"), nickname="Submitter")
    problem = create_problem_with_case(default_server, author["token"], title=unique("Submit "))
    problem_id = problem["id"]
    code = "#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b;}\n"

    submission = submit(
        default_server,
        submitter["token"],
        problem_id,
        language="CPP",
        code=code,
    )
    submission_id = submission["id"]
    assert submission["status"] == "PENDING"
    assert submission["code"] == code
    assert submission["problemTitle"] == problem["title"]

    other = register_user(default_server, username=unique("otherowser"))
    admin_token = default_server.login_admin()
    views = {
        "anonymous": api.get(f"/api/v1/submissions/{submission_id}").assert_ok(),
        "other": api.get(
            f"/api/v1/submissions/{submission_id}", token=other["token"]
        ).assert_ok(),
        "submitter": api.get(
            f"/api/v1/submissions/{submission_id}", token=submitter["token"]
        ).assert_ok(),
        "author": api.get(
            f"/api/v1/submissions/{submission_id}", token=author["token"]
        ).assert_ok(),
        "admin": api.get(
            f"/api/v1/submissions/{submission_id}", token=admin_token
        ).assert_ok(),
    }

    # Detail is fully public: every caller sees the same code and judge fields.
    for name, detail in views.items():
        assert detail["code"] == code, name
        assert detail["compileMessage"] is None, name
        assert detail["judgeMessage"] is None, name
        assert detail["cases"] == [], name
        assert detail["status"] == "PENDING", name

    detail = api.get(f"/api/v1/problems/{problem_id}").assert_ok()
    assert detail["submitCount"] == 1
    assert detail["acceptedCount"] == 0


@pytest.mark.api
def test_submission_list_filters(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("sublist"))
    problem = create_problem_with_case(default_server, author["token"], title=unique("List "))
    first = submit(default_server, author["token"], problem["id"])
    second = submit(default_server, author["token"], problem["id"])

    page = api.get(
        "/api/v1/submissions",
        params={"problemId": problem["id"], "status": "PENDING", "size": 10},
    ).assert_ok()
    ids = {item["id"] for item in page["items"]}
    assert {first["id"], second["id"]} <= ids
    assert page["total"] >= 2

    # The list stays a summary even though the detail endpoint is fully public.
    for item in page["items"]:
        assert "code" not in item
        assert "compileMessage" not in item
        assert "judgeMessage" not in item
        assert "cases" not in item

    by_user = api.get("/api/v1/submissions", params={"userId": author["id"]}).assert_ok()
    assert all(item["userId"] == author["id"] for item in by_user["items"])


@pytest.mark.api
def test_submission_errors(default_server):
    api = default_server.api()
    user = register_user(default_server, username=unique("subbad"))
    token = user["token"]

    api.post(
        "/api/v1/submissions",
        token=token,
        json={"problemId": 999999, "language": "CPP", "code": "int main(){}"},
    ).assert_error(3001, status=404)
    api.post(
        "/api/v1/submissions",
        token=token,
        json={"problemId": 1, "language": "RUST", "code": "fn main(){}"},
    ).assert_error(1000, status=400)
    api.post(
        "/api/v1/submissions",
        token=token,
        json={"problemId": 1, "language": "CPP", "code": ""},
    ).assert_error(1001, status=400)
    api.get("/api/v1/submissions/999999").assert_error(4001, status=404)

    # A problem without testcases cannot be submitted to.
    empty = create_problem_with_case(default_server, token, title=unique("Empty "))
    testcases = api.get(
        f"/api/v1/problems/{empty['id']}/testcases", token=token
    ).assert_ok()
    api.delete(
        f"/api/v1/problems/{empty['id']}/testcases/{testcases[0]['id']}",
        token=token,
    ).assert_ok()
    api.post(
        "/api/v1/submissions",
        token=token,
        json={"problemId": empty["id"], "language": "CPP", "code": "int main(){}"},
    ).assert_error(3003, status=400)


@pytest.mark.api
def test_submission_responses_omit_status_text(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("subnostatus"))
    problem = create_problem_with_case(
        default_server, author["token"], title=unique("No statusText ")
    )
    submission = submit(default_server, author["token"], problem["id"])
    assert "statusText" not in submission

    detail = api.get(
        f"/api/v1/submissions/{submission['id']}", token=author["token"]
    ).assert_ok()
    assert "statusText" not in detail

    anonymous = api.get(f"/api/v1/submissions/{submission['id']}").assert_ok()
    assert "statusText" not in anonymous

    page = api.get(
        "/api/v1/submissions",
        params={"problemId": problem["id"], "size": 10},
    ).assert_ok()
    assert page["items"]
    assert all("statusText" not in item for item in page["items"])
