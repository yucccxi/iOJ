from __future__ import annotations

import json

import pytest

from support.factories import (
    create_interactive_problem,
    register_user,
    replace_testcases,
    submit,
    unique,
    wait_submission,
)
from support.interactor import (
    CPP_ADD,
    INTERACTOR_SEND_ANSWER_THEN_HANG,
    MODE_INTERACTOR,
    interactive_problem,
)

CPP_SUM_THEN_SLEEP_CRASH = r"""
#include <iostream>
#include <chrono>
#include <thread>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    std::cout << (a + b) << std::endl;
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    int *p = nullptr;
    *p = 1;
    return 0;
}
"""

CPP_SUM_THEN_LOOP = r"""
#include <iostream>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    std::cout << (a + b) << std::endl;
    for (;;) {}
}
"""

CPP_SUM_THEN_EXIT1 = r"""
#include <iostream>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    std::cout << (a + b) << std::endl;
    return 1;
}
"""

CPP_NO_OUTPUT_EXIT1 = r"""
#include <iostream>
int main() {
    std::string token;
    std::cin >> token;
    std::cerr << token << std::endl;
    return 1;
}
"""


def _submit(server, author, problem, code: str = CPP_ADD, language: str = "CPP"):
    return submit(server, author["token"], problem["id"], language=language, code=code)


def _wait(server, submission, author, timeout: float = 120.0):
    return wait_submission(server, submission["id"], author["token"], timeout=timeout)


def _problem(server, mode: str, **kwargs):
    return interactive_problem(
        server,
        MODE_INTERACTOR,
        output_text=mode,
        title=unique("Interactive Verdict "),
        **kwargs,
    )


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactive_ac_wa_pe_and_messages(e2e_server, judge_agent):
    author, problem = _problem(e2e_server, "ac")
    detail = _wait(e2e_server, _submit(e2e_server, author, problem), author)
    assert detail["status"] == "ACCEPTED", detail
    assert detail["judgeMessage"] is None
    assert detail["cases"][0]["message"] is None
    assert detail["cases"][0]["status"] == "ACCEPTED"
    assert detail["timeUsedMs"] is not None
    assert detail["memoryUsedKb"] is not None

    for mode, expected_message in [
        ("wamsg", "wrong answer message"),
        ("waempty", None),
        ("pemsg", "format issue"),
        ("peempty", "Presentation Error"),
        ("stderrwa", "wrong from stdout"),
        ("acmsg", "all good"),
    ]:
        author2, problem2 = _problem(e2e_server, mode)
        expected_status = "ACCEPTED" if mode == "acmsg" else "WRONG_ANSWER"
        detail = _wait(e2e_server, _submit(e2e_server, author2, problem2), author2)
        assert detail["status"] == expected_status, (mode, detail)
        assert detail["cases"][0]["message"] == expected_message, (mode, detail)
        assert detail["judgeMessage"] == expected_message, (mode, detail)
        if mode == "stderrwa":
            assert "stderr not shown" not in json.dumps(detail)


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_long_message_is_truncated(e2e_server, judge_agent):
    author, problem = _problem(e2e_server, "longmsg")
    detail = _wait(e2e_server, _submit(e2e_server, author, problem), author)
    assert detail["status"] == "WRONG_ANSWER", detail
    message = detail["cases"][0]["message"]
    assert message == "x" * 1024
    assert detail["judgeMessage"] == message


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_wa_wins_over_later_player_crash_or_tle(e2e_server, judge_agent):
    author, problem = _problem(e2e_server, "wamsg")
    for code in (CPP_SUM_THEN_SLEEP_CRASH, CPP_SUM_THEN_LOOP):
        submission = submit(e2e_server, author["token"], problem["id"], language="CPP", code=code)
        detail = wait_submission(e2e_server, submission["id"], author["token"], timeout=120)
        assert detail["status"] == "WRONG_ANSWER", (code, detail)
        assert detail["cases"][0]["message"] == "wrong answer message"
        assert detail["judgeMessage"] == "wrong answer message"


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_ac_requires_contestant_clean_exit(e2e_server, judge_agent):
    author, problem = _problem(e2e_server, "ac")

    crash = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code=CPP_SUM_THEN_SLEEP_CRASH,
    )
    detail = wait_submission(e2e_server, crash["id"], author["token"], timeout=120)
    assert detail["status"] == "RUNTIME_ERROR", detail
    assert detail["cases"][0]["message"] == "Killed by signal"

    loop = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code=CPP_SUM_THEN_LOOP,
    )
    detail = wait_submission(e2e_server, loop["id"], author["token"], timeout=120)
    assert detail["status"] == "TIME_LIMIT_EXCEEDED", detail
    assert detail["cases"][0]["message"] == "Time Limit Exceeded"

    nonzero = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code=CPP_SUM_THEN_EXIT1,
    )
    detail = wait_submission(e2e_server, nonzero["id"], author["token"], timeout=120)
    assert detail["status"] == "RUNTIME_ERROR", detail
    assert detail["cases"][0]["message"] == "Non-zero exit code"


@pytest.mark.e2e
@pytest.mark.isolate
def test_player_stderr_is_not_leaked_in_interactive_messages(e2e_server, judge_agent):
    secret = "SECRET_TOKEN_7f3a91"
    author = register_user(e2e_server, username=unique("ileak"))
    problem = create_interactive_problem(
        e2e_server,
        author["token"],
        INTERACTOR_SEND_ANSWER_THEN_HANG,
        input_text="1 2\n",
        output_text=secret,
        title=unique("Interactive Leak "),
    )
    submission = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code=CPP_NO_OUTPUT_EXIT1,
    )
    detail = wait_submission(e2e_server, submission["id"], author["token"], timeout=120)
    assert detail["status"] == "RUNTIME_ERROR", detail
    message = detail["cases"][0]["message"]
    assert message == "Non-zero exit code"
    assert detail["judgeMessage"] == "Non-zero exit code"
    progress = e2e_server.api().get(
        "/api/v1/submissions/progress", params={"ids": submission["id"]}
    ).assert_ok()
    assert secret not in json.dumps(detail)
    assert secret not in json.dumps(progress)


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactive_multi_testcase_fail_fast(e2e_server, judge_agent):
    author, problem = _problem(e2e_server, "waforce", publish=False)
    replace_testcases(
        e2e_server,
        author["token"],
        problem["id"],
        [
            {"input": "1 2\n", "output": "waforce\n"},
            {"input": "3 4\n", "output": "waforce\n"},
        ],
    )
    from support.factories import submit_problem

    submit_problem(e2e_server, author["token"], problem["id"])
    submission = _submit(e2e_server, author, problem)
    detail = _wait(e2e_server, submission, author)
    assert detail["status"] == "WRONG_ANSWER", detail
    assert len(detail["cases"]) == 1
    assert detail["cases"][0]["ordinal"] == 1
