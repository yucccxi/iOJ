from __future__ import annotations

import pytest

from support.factories import (
    create_problem,
    register_user,
    replace_testcases,
    submit,
    submit_problem,
    unique,
    wait_submission,
)


CHECKER = r"""
#include <fstream>
#include <iostream>
#include <string>
int main() {
    std::ifstream output("output.txt");
    std::string token;
    output >> token;
    if (token == "ok") return 0;
    if (token == "okmsg") { std::cout << "all good\n"; return 0; }
    if (token == "okempty") return 0;
    if (token == "bad") { std::cout << "bad token\n"; return 1; }
    if (token == "pe") { std::cout << "PE token\n"; return 2; }
    if (token == "peempty") return 2;
    if (token == "stderr-wa") { std::cerr << "stderr not shown\n"; return 1; }
    if (token == "longmsg") { std::cout << std::string(2000, 'x'); return 1; }
    if (token == "boom") { std::cerr << "checker boom\n"; return 3; }
    return 1;
}
"""


def _setup(server, checker_source: str = CHECKER):
    author = register_user(server, username=unique("checker"))
    problem = create_problem(
        server,
        author["token"],
        title=unique("Checker "),
    )
    replace_testcases(
        server,
        author["token"],
        problem["id"],
        [{"input": "", "output": "anything\n"}],
    )
    if checker_source:
        server.api().put(
            f"/api/v1/problems/{problem['id']}/checker",
            token=author["token"],
            json={"code": checker_source},
        ).assert_ok()
    return author, submit_problem(server, author["token"], problem["id"])


def _submit_token(server, author, problem, token: str):
    return submit(
        server,
        author["token"],
        problem["id"],
        language="PYTHON3",
        code=f"print({token!r})\n",
    )


@pytest.mark.e2e
@pytest.mark.isolate
def test_checker_accepts_and_rejects_with_messages(e2e_server, judge_agent):
    author, problem = _setup(e2e_server)

    accepted = _submit_token(e2e_server, author, problem, "ok")
    detail = wait_submission(
        e2e_server, accepted["id"], author["token"], timeout=120
    )
    assert detail["status"] == "ACCEPTED", detail
    assert detail["judgeMessage"] is None
    assert detail["cases"][0]["message"] is None

    wrong = _submit_token(e2e_server, author, problem, "bad")
    detail = wait_submission(e2e_server, wrong["id"], author["token"], timeout=120)
    assert detail["status"] == "WRONG_ANSWER", detail
    assert detail["cases"][0]["message"] == "bad token"
    assert detail["judgeMessage"] == "bad token"

    presentation = _submit_token(e2e_server, author, problem, "pe")
    detail = wait_submission(
        e2e_server, presentation["id"], author["token"], timeout=120
    )
    assert detail["status"] == "WRONG_ANSWER", detail
    assert detail["cases"][0]["message"] == "PE token"
    assert detail["judgeMessage"] == "PE token"

    broken = _submit_token(e2e_server, author, problem, "boom")
    detail = wait_submission(e2e_server, broken["id"], author["token"], timeout=120)
    assert detail["status"] == "CHECKER_ERROR", detail
    messages = [detail.get("judgeMessage")] + [
        case.get("message") for case in detail.get("cases", [])
    ]
    assert any("boom" in (message or "") for message in messages), detail
    assert "boom" in (detail.get("judgeMessage") or "")


@pytest.mark.e2e
@pytest.mark.isolate
def test_broken_checker_compile_is_checker_error(e2e_server, judge_agent):
    author, problem = _setup(e2e_server, "this is not C++")
    submission = _submit_token(e2e_server, author, problem, "ok")
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "CHECKER_ERROR", detail


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_checker_timeout_is_checker_error(e2e_server, judge_agent):
    author, problem = _setup(e2e_server, "int main(){ for(;;){} }\n")
    submission = _submit_token(e2e_server, author, problem, "ok")
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "CHECKER_ERROR", detail


@pytest.mark.e2e
@pytest.mark.isolate
def test_checker_ac_message_comes_from_stdout(e2e_server, judge_agent):
    author, problem = _setup(e2e_server)
    submission = _submit_token(e2e_server, author, problem, "okmsg")
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "ACCEPTED", detail
    assert detail["cases"][0]["message"] == "all good"
    assert detail["judgeMessage"] == "all good"


@pytest.mark.e2e
@pytest.mark.isolate
def test_checker_ac_without_stdout_has_no_message(e2e_server, judge_agent):
    author, problem = _setup(e2e_server)
    submission = _submit_token(e2e_server, author, problem, "okempty")
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "ACCEPTED", detail
    assert detail["cases"][0]["message"] is None
    assert detail["judgeMessage"] is None


@pytest.mark.e2e
@pytest.mark.isolate
def test_checker_pe_without_stdout_uses_presentation_error(e2e_server, judge_agent):
    author, problem = _setup(e2e_server)
    submission = _submit_token(e2e_server, author, problem, "peempty")
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "WRONG_ANSWER", detail
    assert detail["cases"][0]["message"] == "Presentation Error"
    assert detail["judgeMessage"] == "Presentation Error"


@pytest.mark.e2e
@pytest.mark.isolate
def test_checker_wa_uses_stdout_only(e2e_server, judge_agent):
    author, problem = _setup(e2e_server)
    submission = _submit_token(e2e_server, author, problem, "stderr-wa")
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "WRONG_ANSWER", detail
    assert detail["cases"][0]["message"] is None
    assert detail["judgeMessage"] is None


@pytest.mark.e2e
@pytest.mark.isolate
def test_checker_long_message_is_truncated(e2e_server, judge_agent):
    author, problem = _setup(e2e_server)
    submission = _submit_token(e2e_server, author, problem, "longmsg")
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "WRONG_ANSWER", detail
    message = detail["cases"][0]["message"]
    assert len(message) == 1024
    assert message == "x" * 1024
    assert detail["judgeMessage"] == message
