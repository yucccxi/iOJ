from __future__ import annotations

import pytest

from support.factories import (
    create_problem,
    register_user,
    replace_testcases,
    submit,
    submit_problem,
    unique,
)
from support.proc import wait_until
from support.ws import JudgeWs


def _progress(server, ids):
    return server.api().get(
        "/api/v1/submissions/progress",
        params={"ids": ",".join(str(item) for item in ids)},
    )


@pytest.mark.judge
def test_progress_is_public_memory_only_and_expires_after_retention(progress_server):
    server = progress_server
    author = register_user(server, username=unique("progress"))
    problem = create_problem(server, author["token"], title=unique("Progress "))
    replace_testcases(
        server,
        author["token"],
        problem["id"],
        [
            {"input": "1 2\n", "output": "3\n"},
            {"input": "2 3\n", "output": "5\n"},
        ],
    )
    submit_problem(server, author["token"], problem["id"])
    submission = submit(server, author["token"], problem["id"])

    pending = _progress(server, [submission["id"]]).assert_ok()
    assert pending["items"][0]["status"] == "PENDING"
    assert pending["items"][0]["cases"] == []

    key = server.api().post(
        "/api/v1/admin/judge-keys",
        token=server.login_admin(),
        json={"name": unique("progress-key-")},
    ).assert_ok()["key"]
    node_id = unique("progress-node-")

    with JudgeWs(server, key, node_id) as ws:
        task = ws.wait_task()
        assert task["submissionId"] == submission["id"]
        assert len(task["testcaseRefs"]) == 2

        active = _progress(server, [submission["id"]]).assert_ok()["items"][0]
        assert active["status"] == "JUDGING"
        assert active["totalCases"] == 2
        assert active["executedCases"] == 0

        ws.progress(task, 1, "ACCEPTED", message="congratulations!")
        one_case = wait_until(
            lambda: (
                lambda body: body["items"][0]
                if body["items"] and body["items"][0]["executedCases"] == 1
                else False
            )(_progress(server, [submission["id"]]).assert_ok()),
            timeout=5,
            description="first progress case",
        )
        # Anonymous visitors see per-case results and messages.
        assert one_case["cases"][0]["message"] == "congratulations!"
        assert one_case["totalCases"] == 2

        ws.result(
            task,
            "ACCEPTED",
            cases=[
                {"ordinal": 1, "status": "ACCEPTED", "timeUsedMs": 1, "memoryUsedKb": 1024},
                {"ordinal": 2, "status": "ACCEPTED", "timeUsedMs": 1, "memoryUsedKb": 1024},
            ],
        )
        ack = ws.wait_result_ack()
        assert ack["success"] is True

    completed = _progress(server, [submission["id"]]).assert_ok()["items"][0]
    assert completed["status"] == "ACCEPTED"
    assert completed["executedCases"] == 2
    assert len(completed["cases"]) == 2
    deduped = _progress(server, [submission["id"], submission["id"]]).assert_ok()
    assert len(deduped["items"]) == 1

    wait_until(
        lambda: _progress(server, [submission["id"]]).assert_ok()["items"] == [],
        timeout=5,
        description="completed progress cleanup",
    )

    # Unknown, duplicate and over-limit ids.
    assert _progress(server, [999_999_999]).assert_ok()["items"] == []
    too_many = _progress(server, list(range(1, 102)))
    too_many.assert_error(1000, status=400)
