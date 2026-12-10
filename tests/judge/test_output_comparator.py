from __future__ import annotations

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
    wait_submission,
)


CASES = [
    ("1 2\n3\n", "1 2   \n3\t\n\n\n", "ACCEPTED"),
    ("a\nb\n", "a\r\nb\r\n", "ACCEPTED"),
    ("3\n", "4\n", "WRONG_ANSWER"),
    ("3\n", "3\n0\n", "WRONG_ANSWER"),
    ("  a\n", "a\n", "WRONG_ANSWER"),
    ("", "\n\n", "ACCEPTED"),
]


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.parametrize(("expected", "actual", "status"), CASES)
def test_output_comparator_through_real_judge(e2e_server, judge_agent, expected, actual, status):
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
