from __future__ import annotations

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
    wait_submission,
)


def _wa_message(actual: str, expected: str) -> str:
    return f"Wrong answer at token 1: contestant output: {actual}, expected: {expected}"


@pytest.mark.e2e
@pytest.mark.isolate
def test_compile_message_is_public_after_compilation_error(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("pubceauthor"))
    problem = create_problem_with_case(
        e2e_server, author["token"], title=unique("Public CE ")
    )
    code = "int main( { return 0; }\n"
    submission = submit(
        e2e_server, author["token"], problem["id"], language="CPP", code=code
    )
    detail = wait_submission(e2e_server, submission["id"], author["token"], timeout=120)

    assert detail["status"] == "COMPILATION_ERROR", detail
    assert detail["compileMessage"]
    assert detail["judgeMessage"] is None
    assert detail["cases"] == []
    assert detail["code"] == code

    anonymous = e2e_server.api().get(
        f"/api/v1/submissions/{submission['id']}"
    ).assert_ok()
    assert anonymous["code"] == code
    assert anonymous["compileMessage"] == detail["compileMessage"]
    assert anonymous["judgeMessage"] is None
    assert anonymous["cases"] == []


@pytest.mark.e2e
@pytest.mark.isolate
def test_judge_message_and_cases_are_public_after_wrong_answer(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("pubwaauthor"))
    submitter = register_user(e2e_server, username=unique("pubwasub"))
    problem = create_problem_with_case(
        e2e_server,
        author["token"],
        title=unique("Public WA "),
        input_text="1 2\n",
        output_text="3\n",
    )
    code = "print(4)\n"
    submission = submit(
        e2e_server, submitter["token"], problem["id"], language="PYTHON3", code=code
    )
    detail = wait_submission(
        e2e_server, submission["id"], submitter["token"], timeout=120
    )
    expected = _wa_message("4", "3")

    assert detail["status"] == "WRONG_ANSWER", detail
    assert detail["judgeMessage"] == expected
    assert detail["cases"][0]["message"] == expected
    assert detail["code"] == code

    anonymous = e2e_server.api().get(
        f"/api/v1/submissions/{submission['id']}"
    ).assert_ok()
    assert anonymous["code"] == code
    assert anonymous["judgeMessage"] == expected
    assert anonymous["cases"][0]["message"] == expected


@pytest.mark.e2e
@pytest.mark.isolate
def test_hidden_problem_judge_info_is_public(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("pubhiddenauthor"))
    problem = create_problem_with_case(
        e2e_server,
        author["token"],
        title=unique("Public Hidden "),
        input_text="1 2\n",
        output_text="3\n",
    )
    e2e_server.api().patch(
        f"/api/v1/admin/problems/{problem['id']}/status",
        token=e2e_server.login_admin(),
        json={"status": "HIDDEN"},
    ).assert_ok()
    e2e_server.api().get(f"/api/v1/problems/{problem['id']}").assert_error(
        3002, status=403
    )

    code = "print(4)\n"
    submission = submit(
        e2e_server, author["token"], problem["id"], language="PYTHON3", code=code
    )
    detail = wait_submission(e2e_server, submission["id"], author["token"], timeout=120)
    expected = _wa_message("4", "3")
    assert detail["status"] == "WRONG_ANSWER", detail

    anonymous = e2e_server.api().get(
        f"/api/v1/submissions/{submission['id']}"
    ).assert_ok()
    assert anonymous["code"] == code
    assert anonymous["judgeMessage"] == expected
    assert anonymous["cases"][0]["message"] == expected
