from __future__ import annotations

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)
from support.proc import wait_until
from support.ws import JudgeWs


def _setup(server):
    author = register_user(server, username=unique("lease"))
    problem = create_problem_with_case(server, author["token"], title=unique("Lease "))
    submission = submit(server, author["token"], problem["id"])
    key = server.api().post(
        "/api/v1/admin/judge-keys",
        token=server.login_admin(),
        json={"name": unique("lease-key-")},
    ).assert_ok()["key"]
    node_id = unique("lease-node-")
    return author, problem, submission, key, node_id


@pytest.mark.judge
def test_expired_lease_is_requeued_and_dispatched_again(lease_server):
    server = lease_server
    author, problem, submission, key, node_id = _setup(server)

    with JudgeWs(server, key, node_id) as ws:
        task = ws.wait_task()
        assert server.api().get(
            f"/api/v1/submissions/{submission['id']}", token=author["token"]
        ).assert_ok()["status"] == "JUDGING"

        wait_until(
            lambda: server.api().get(
                f"/api/v1/submissions/{submission['id']}", token=author["token"]
            ).assert_ok()["status"] == "PENDING",
            timeout=10,
            description="lease reaper to requeue",
        )

        reclaimed = ws.wait_task(timeout=10)
        assert reclaimed["submissionId"] == submission["id"]
        assert reclaimed["claimToken"] != task["claimToken"]


@pytest.mark.judge
def test_lease_attempt_limit_marks_system_error(lease_server):
    server = lease_server
    author, problem, submission, key, node_id = _setup(server)

    with JudgeWs(server, key, node_id) as ws:
        for attempt in range(1, 4):
            task = ws.wait_task(timeout=10)
            assert task["submissionId"] == submission["id"]
            if attempt < 3:
                wait_until(
                    lambda: server.api().get(
                        f"/api/v1/submissions/{submission['id']}", token=author["token"]
                    ).assert_ok()["status"] == "PENDING",
                    timeout=10,
                    description="lease reaper to requeue",
                )

        def failed():
            detail = server.api().get(
                f"/api/v1/submissions/{submission['id']}", token=author["token"]
            ).assert_ok()
            return detail if detail["status"] == "SYSTEM_ERROR" else False

        detail = wait_until(failed, timeout=10, description="lease attempt limit to fail")
    assert detail["status"] == "SYSTEM_ERROR"
    assert "多次领取" in (detail.get("judgeMessage") or "")
