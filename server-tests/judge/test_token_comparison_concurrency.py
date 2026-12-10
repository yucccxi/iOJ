from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    unique,
    wait_submission,
)
from support.http import ApiClient


CONCURRENCY = 8


@pytest.mark.stress
@pytest.mark.isolate
@pytest.mark.slow
def test_concurrent_token_messages_are_isolated(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("cmpconc"))
    problem = create_problem_with_case(
        e2e_server,
        author["token"],
        title=unique("Concurrent Comparator "),
        input_text="",
        output_text="a b c\n",
    )

    def submit_once(index: int):
        api = ApiClient(e2e_server.base_url)
        try:
            return api.post(
                "/api/v1/submissions",
                token=author["token"],
                json={
                    "problemId": problem["id"],
                    "language": "PYTHON3",
                    "code": f"print('a b x{index}')\n",
                },
            ).assert_ok()
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        submissions = list(pool.map(submit_once, range(CONCURRENCY)))

    for index, submission in enumerate(submissions):
        detail = wait_submission(
            e2e_server, submission["id"], author["token"], timeout=120
        )
        expected = (
            f"Wrong answer at token 3: contestant output: x{index}, expected: c"
        )
        assert detail["status"] == "WRONG_ANSWER", detail
        assert detail["cases"][0]["message"] == expected, detail
        assert detail["judgeMessage"] == expected, detail
