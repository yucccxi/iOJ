from __future__ import annotations

import pytest

from support.factories import (
    create_problem,
    create_problem_with_case,
    register_user,
    replace_testcases,
    submit,
    unique,
    wait_submission,
)


def _message(index: int, actual: str, expected: str) -> str:
    return (
        f"Wrong answer at token {index}: contestant output: {actual}, expected: {expected}"
    )


ACCEPTED = "congratulations!"
LONG_EXPECTED = "a" * 1100
LONG_ACTUAL = "b" * 1100
LONG_EXPECTED_DISPLAY = "a" * 200 + "..."
LONG_ACTUAL_DISPLAY = "b" * 200 + "..."

CASES = [
    ("1 2\n3\n", "1 2\n3\n", "ACCEPTED", ACCEPTED),
    ("1 2\n3\n", "1 2   \n3   \n", "ACCEPTED", ACCEPTED),
    ("a\nb\n", "a\r\nb\r\n", "ACCEPTED", ACCEPTED),
    ("a\n", " a\n", "WRONG_ANSWER", _message(1, "<empty>", "a")),
    ("a\n", "  a\n", "WRONG_ANSWER", _message(1, "<empty>", "a")),
    ("a b\n", "a  b\n", "WRONG_ANSWER", _message(2, "<empty>", "b")),
    ("a b\n", "a b\n", "ACCEPTED", ACCEPTED),
    ("a b\n", "a\nb\n", "WRONG_ANSWER", _message(2, "<missing>", "b")),
    ("a\nb\n", "a b\n", "WRONG_ANSWER", _message(2, "b", "<missing>")),
    ("a\nb\n", "a\n\nb\n", "WRONG_ANSWER", _message(2, "<missing>", "b")),
    ("a\n", "a\nb\n", "WRONG_ANSWER", _message(2, "b", "<missing>")),
    ("a\nb\n", "a\n", "WRONG_ANSWER", _message(2, "<missing>", "b")),
    ("1 2 3\n", "1 2 4\n", "WRONG_ANSWER", _message(3, "4", "3")),
    ("1 2\n3 4\n", "1 2\n3 5\n", "WRONG_ANSWER", _message(4, "5", "4")),
    ("1 2 3\n", "1 2\n", "WRONG_ANSWER", _message(3, "<missing>", "3")),
    ("1 2\n", "1 2 3\n", "WRONG_ANSWER", _message(3, "3", "<missing>")),
    ("", "   \n\n", "ACCEPTED", ACCEPTED),
    ("", "x\n", "WRONG_ANSWER", _message(1, "x", "<missing>")),
    ("x\n", "", "WRONG_ANSWER", _message(1, "<missing>", "x")),
    ("a\n", "a\n\n\n", "ACCEPTED", ACCEPTED),
    ("a\tb\n", "a b\n", "WRONG_ANSWER", _message(1, "a", "a\tb")),
    ("a\tb\n", "a\tb\n", "ACCEPTED", ACCEPTED),
    ("a\n", "a\t\n", "WRONG_ANSWER", _message(1, "a\t", "a")),
    ("a\n", "a\n\t\n", "WRONG_ANSWER", _message(2, "\t", "<missing>")),
    (
        LONG_EXPECTED + "\n",
        LONG_ACTUAL + "\n",
        "WRONG_ANSWER",
        _message(1, LONG_ACTUAL_DISPLAY, LONG_EXPECTED_DISPLAY),
    ),
    ("a  b\n", "a x b\n", "WRONG_ANSWER", _message(2, "x", "<empty>")),
    ("a\n", "a\n   \n", "ACCEPTED", ACCEPTED),
    ("a\n\nb\n", "a\n   \nb\n", "ACCEPTED", ACCEPTED),
    ("  a\n", "a\n", "WRONG_ANSWER", _message(1, "a", "<empty>")),
    (
        "1 2\n3\n",
        "1 2   \n3\t\n\n\n",
        "WRONG_ANSWER",
        _message(3, "3\t", "3"),
    ),
]


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.parametrize(("expected", "actual", "status", "message"), CASES)
def test_output_comparator_through_real_judge(
    e2e_server, judge_agent, expected, actual, status, message
):
    author = register_user(e2e_server, username=unique("cmp"))
    problem = create_problem_with_case(
        e2e_server,
        author["token"],
        title=unique("Comparator "),
        input_text="",
        output_text=expected,
    )
    code = f"import sys\nsys.stdout.write({actual!r})\n"
    submission = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="PYTHON3",
        code=code,
    )
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == status, (
        f"expected {status}, got {detail['status']}; "
        f"cases={detail.get('cases')!r} judge={detail.get('judgeMessage')!r}"
    )
    assert detail["judgeMessage"] == message
    assert len(detail["cases"]) == 1, detail
    assert detail["cases"][0]["status"] == status
    assert detail["cases"][0]["message"] == message
    assert "statusText" not in detail
    assert "statusText" not in detail["cases"][0]


@pytest.mark.e2e
@pytest.mark.isolate
def test_token_message_is_masked_for_other_users(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("cmpauthor"))
    submitter = register_user(e2e_server, username=unique("cmpsub"))
    other = register_user(e2e_server, username=unique("cmpother"))
    problem = create_problem_with_case(
        e2e_server,
        author["token"],
        title=unique("Masked Comparator "),
        input_text="",
        output_text="3\n",
    )
    submission = submit(
        e2e_server,
        submitter["token"],
        problem["id"],
        language="PYTHON3",
        code="print(4)\n",
    )
    detail = wait_submission(
        e2e_server, submission["id"], submitter["token"], timeout=120
    )
    expected_message = _message(1, "4", "3")
    assert detail["status"] == "WRONG_ANSWER", detail
    assert detail["judgeMessage"] == expected_message
    assert detail["cases"][0]["message"] == expected_message
    assert detail["code"] is not None

    anonymous = e2e_server.api().get(f"/api/v1/submissions/{submission['id']}").assert_ok()
    assert anonymous["cases"] == []
    assert anonymous["judgeMessage"] is None
    assert anonymous["code"] is None

    other_view = e2e_server.api().get(
        f"/api/v1/submissions/{submission['id']}", token=other["token"]
    ).assert_ok()
    assert other_view["cases"] == []
    assert other_view["judgeMessage"] is None
    assert other_view["code"] is None

    author_view = e2e_server.api().get(
        f"/api/v1/submissions/{submission['id']}", token=author["token"]
    ).assert_ok()
    assert author_view["judgeMessage"] == expected_message
    assert author_view["cases"][0]["message"] == expected_message

    admin_view = e2e_server.api().get(
        f"/api/v1/submissions/{submission['id']}",
        token=e2e_server.login_admin(),
    ).assert_ok()
    assert admin_view["judgeMessage"] == expected_message
    assert admin_view["cases"][0]["message"] == expected_message


@pytest.mark.e2e
@pytest.mark.isolate
def test_ac_message_is_written_for_every_case(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("cmpmulti"))
    problem = create_problem(
        e2e_server,
        author["token"],
        title=unique("Multi AC "),
    )
    replace_testcases(
        e2e_server,
        author["token"],
        problem["id"],
        [
            {"input": "1\n", "output": "1\n"},
            {"input": "2\n", "output": "2\n"},
        ],
    )
    submission = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="PYTHON3",
        code="import sys\nsys.stdout.write(sys.stdin.read())\n",
    )
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "ACCEPTED", detail
    assert len(detail["cases"]) == 2, detail
    for case in detail["cases"]:
        assert case["status"] == "ACCEPTED"
        assert case["message"] == ACCEPTED
    assert detail["judgeMessage"] == ACCEPTED
