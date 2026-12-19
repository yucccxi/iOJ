from __future__ import annotations

import pytest

from support.factories import submit, unique, wait_submission
from support.interactor import (
    CPP_ADD,
    CPP_NO_STDIO,
    INTERACTOR_NEVER_OPENS,
    INTERACTOR_NEVER_OPENS_CLEAN,
    INTERACTOR_ONLY_READS,
    INTERACTOR_OPENS_BOTH_NO_WRITE,
    INTERACTOR_REVERSED_OPEN,
    MODE_INTERACTOR,
    interactive_problem,
)

CPP_WAITING_FOR_INPUT = r"""
#include <iostream>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    std::cout << (a + b) << std::endl;
    return 0;
}
"""

CPP_IGNORE_STDIO_SLEEP = r"""
#include <chrono>
#include <thread>
int main() {
    std::this_thread::sleep_for(std::chrono::milliseconds(200));
    return 0;
}
"""

CPP_CHECK_NO_SECRET_FILES = r"""
#include <cstdio>
#include <iostream>
int main() {
    FILE *answer = fopen("answer.txt", "r");
    FILE *input = fopen("input.txt", "r");
    if (answer || input) return 42;
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    std::cout << (a + b) << std::endl;
    return 0;
}
"""


def _run(server, interactor_source, code=CPP_ADD, *, output_text="ac", timeout=120, **kwargs):
    author, problem = interactive_problem(
        server,
        interactor_source,
        output_text=output_text,
        title=unique("Interactive Failure "),
        **kwargs,
    )
    submission = submit(
        server, author["token"], problem["id"], language="CPP", code=code
    )
    detail = wait_submission(server, submission["id"], author["token"], timeout=timeout)
    return author, problem, detail


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_never_opening_fifo_is_cleaned_up(e2e_server, judge_agent):
    author, _, detail = _run(e2e_server, INTERACTOR_NEVER_OPENS)
    assert detail["status"] == "CHECKER_ERROR", detail
    assert "never opened any fifo" in (detail["judgeMessage"] or "")

    # A clean exit 0 from the interactor leaves the waiting contestant until its exit grace,
    # which succeeds without blocking the cleanup thread.
    _, _, detail = _run(
        e2e_server, INTERACTOR_NEVER_OPENS_CLEAN, timeout=120
    )
    assert detail["status"] == "TIME_LIMIT_EXCEEDED", detail
    assert detail["judgeMessage"] == "Time Limit Exceeded"

    # The agent is still healthy after both cleanup paths.
    healthy_author, healthy_problem = interactive_problem(
        e2e_server,
        MODE_INTERACTOR,
        output_text="ac",
        title=unique("Interactive Healthy "),
    )
    submission = submit(
        e2e_server,
        healthy_author["token"],
        healthy_problem["id"],
        language="CPP",
        code=CPP_ADD,
    )
    healthy = wait_submission(
        e2e_server, submission["id"], healthy_author["token"], timeout=120
    )
    assert healthy["status"] == "ACCEPTED", healthy


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_interactor_opening_only_one_fifo_times_out_and_cleans_up(e2e_server, judge_agent):
    _, _, detail = _run(
        e2e_server,
        INTERACTOR_ONLY_READS,
        code=CPP_WAITING_FOR_INPUT,
        time_limit_ms=500,
        timeout=120,
    )
    assert detail["status"] == "TIME_LIMIT_EXCEEDED", detail
    assert detail["judgeMessage"] == "Time Limit Exceeded"


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_opening_fifos_in_reverse_order_works(e2e_server, judge_agent):
    _, _, detail = _run(
        e2e_server,
        INTERACTOR_REVERSED_OPEN,
        code=CPP_ADD,
        output_text="",
    )
    assert detail["status"] == "ACCEPTED", detail


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_interactor_never_outputting_times_out(e2e_server, judge_agent):
    _, _, detail = _run(
        e2e_server,
        INTERACTOR_OPENS_BOTH_NO_WRITE,
        code=CPP_WAITING_FOR_INPUT,
        time_limit_ms=500,
        timeout=120,
    )
    assert detail["status"] == "TIME_LIMIT_EXCEEDED", detail
    assert detail["judgeMessage"] == "Time Limit Exceeded"


@pytest.mark.e2e
@pytest.mark.isolate
def test_contestant_ignoring_stdio_is_still_judged(e2e_server, judge_agent):
    author, problem = interactive_problem(
        e2e_server,
        MODE_INTERACTOR,
        output_text="ac",
        title=unique("Interactive No Stdio "),
    )
    submission = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code=CPP_IGNORE_STDIO_SLEEP,
    )
    detail = wait_submission(e2e_server, submission["id"], author["token"], timeout=120)
    assert detail["status"] == "WRONG_ANSWER", detail

    # Pure non-stdio exit 0 is accepted only when the interactor itself returns 0.
    author2, problem2 = interactive_problem(
        e2e_server,
        INTERACTOR_NEVER_OPENS_CLEAN,
        output_text="",
        title=unique("Interactive Silent Exit "),
    )
    submission2 = submit(
        e2e_server,
        author2["token"],
        problem2["id"],
        language="CPP",
        code=CPP_NO_STDIO,
    )
    detail2 = wait_submission(
        e2e_server, submission2["id"], author2["token"], timeout=120
    )
    assert detail2["status"] == "ACCEPTED", detail2


@pytest.mark.e2e
@pytest.mark.isolate
def test_contestant_cannot_read_input_or_answer_files(e2e_server, judge_agent):
    _, _, detail = _run(
        e2e_server,
        MODE_INTERACTOR,
        code=CPP_CHECK_NO_SECRET_FILES,
        output_text="ac",
    )
    assert detail["status"] == "ACCEPTED", detail
