from __future__ import annotations

import pytest

from support.factories import submit, unique, wait_submission
from support.interactor import CPP_ADD, MODE_INTERACTOR, interactive_problem


def _run(server, interactor_source, *, mode=None, output_text="ac", timeout=120):
    if mode is not None:
        author, problem = interactive_problem(
            server,
            interactor_source,
            output_text=mode,
            title=unique("Interactor Error "),
        )
    else:
        author, problem = interactive_problem(
            server,
            interactor_source,
            output_text=output_text,
            title=unique("Interactor Error "),
        )
    submission = submit(
        server, author["token"], problem["id"], language="CPP", code=CPP_ADD
    )
    return wait_submission(server, submission["id"], author["token"], timeout=timeout)


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_compile_failure_is_checker_error_without_cases(e2e_server, judge_agent):
    detail = _run(e2e_server, "this is not valid C++")
    assert detail["status"] == "CHECKER_ERROR", detail
    assert detail["cases"] == []
    assert detail["judgeMessage"]
    assert "interactor" in detail["judgeMessage"].lower() or "error" in detail["judgeMessage"].lower()


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_exit_codes_and_stderr_diagnostics(e2e_server, judge_agent):
    detail = _run(e2e_server, MODE_INTERACTOR, mode="exit3")
    assert detail["status"] == "CHECKER_ERROR", detail
    assert "interactor boom" in (detail["cases"][0]["message"] or "")
    assert "interactor boom" in (detail["judgeMessage"] or "")

    detail = _run(e2e_server, MODE_INTERACTOR, mode="exit3both")
    assert detail["status"] == "CHECKER_ERROR", detail
    assert detail["cases"][0]["message"] == "stderr diagnostic"
    assert detail["judgeMessage"] == "stderr diagnostic"
    assert "stdout not used" not in (detail["judgeMessage"] or "")


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_crash_is_checker_error(e2e_server, judge_agent):
    detail = _run(e2e_server, MODE_INTERACTOR, mode="crash")
    assert detail["status"] == "CHECKER_ERROR", detail
    assert detail["cases"], detail
    assert detail["cases"][0]["status"] == "CHECKER_ERROR"
    assert detail["judgeMessage"] == detail["cases"][0]["message"]
    assert detail["judgeMessage"]


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_interactor_timeout_is_checker_error(e2e_server, judge_agent):
    detail = _run(e2e_server, MODE_INTERACTOR, mode="sleep", timeout=120)
    assert detail["status"] == "CHECKER_ERROR", detail
    assert "time limit" in (detail["judgeMessage"] or "").lower()


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_interactor_memory_limit_is_checker_error(e2e_server, judge_agent):
    detail = _run(e2e_server, MODE_INTERACTOR, mode="oom", timeout=120)
    assert detail["status"] == "CHECKER_ERROR", detail
    assert detail["judgeMessage"]
