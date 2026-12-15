from __future__ import annotations

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)


CODE = "#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b;}\n"


@pytest.mark.api
def test_unpublished_problem_submission_detail_is_public(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("draftauthor"))
    other = register_user(review_server, username=unique("draftother"))
    problem = create_problem_with_case(
        review_server, author["token"], title=unique("Draft Public ")
    )
    assert problem["status"] == "PENDING_REVIEW"

    submission = submit(
        review_server, author["token"], problem["id"], language="CPP", code=CODE
    )

    # The problem itself is invisible to anonymous readers and other users.
    api.get(f"/api/v1/problems/{problem['id']}").assert_error(3002, status=403)
    api.get(f"/api/v1/problems/{problem['id']}", token=other["token"]).assert_error(
        3002, status=403
    )

    # The submission detail is fully public even though the problem is unpublished.
    for token in (None, other["token"]):
        detail = api.get(
            f"/api/v1/submissions/{submission['id']}", token=token
        ).assert_ok()
        assert detail["code"] == CODE
        assert detail["problemTitle"] == problem["title"]


@pytest.mark.api
def test_hidden_problem_submission_detail_is_public(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("hiddenauthor"))
    submitter = register_user(default_server, username=unique("hiddensubmit"))
    other = register_user(default_server, username=unique("hiddenother"))
    problem = create_problem_with_case(
        default_server, author["token"], title=unique("Hidden Public ")
    )
    submission = submit(
        default_server, submitter["token"], problem["id"], language="CPP", code=CODE
    )

    api.patch(
        f"/api/v1/admin/problems/{problem['id']}/status",
        token=default_server.login_admin(),
        json={"status": "HIDDEN"},
    ).assert_ok()
    api.get(f"/api/v1/problems/{problem['id']}").assert_error(3002, status=403)

    for token in (None, other["token"]):
        detail = api.get(
            f"/api/v1/submissions/{submission['id']}", token=token
        ).assert_ok()
        assert detail["code"] == CODE
        assert detail["problemTitle"] == problem["title"]
