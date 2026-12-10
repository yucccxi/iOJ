from __future__ import annotations

from datetime import timedelta

import pytest

from support import settings
from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)
from support.proc import wait_until


ALL_LANGUAGES = ["JAVA", "CPP", "C", "PYTHON3"]


def _claim(api, key: str, node_id: str):
    return api.post(
        "/internal/judge/tasks/claim",
        token=key,
        json={
            "nodeId": node_id,
            "maxTasks": 1,
            "languages": ALL_LANGUAGES,
            "protocolVersion": 5,
        },
    ).assert_ok()["tasks"]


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
    server.api().post(
        "/internal/judge/nodes/heartbeat",
        token=key,
        json={
            "nodeId": node_id,
            "hostname": "lease-host",
            "version": "0.0.1",
            "languages": ALL_LANGUAGES,
            "maxConcurrency": 1,
            "runningTasks": 0,
            "isolateVersion": "test",
        },
    ).assert_ok()
    tasks = _claim(server.api(), key, node_id)
    assert tasks and tasks[0]["submissionId"] == submission["id"]
    return author, problem, submission, key, node_id, tasks[0]


@pytest.mark.judge
def test_expired_lease_is_requeued_and_claimable(lease_server):
    server = lease_server
    author, problem, submission, key, node_id, task = _setup(server)
    assert server.api().get(
        f"/api/v1/submissions/{submission['id']}", token=author["token"]
    ).assert_ok()["status"] == "JUDGING"

    server.db.execute(
        "UPDATE submissions SET lease_expires_at = %s WHERE id = %s",
        (settings.now_local() - timedelta(seconds=5), submission["id"]),
    )

    wait_until(
        lambda: server.api().get(
            f"/api/v1/submissions/{submission['id']}", token=author["token"]
        ).assert_ok()["status"] == "PENDING",
        timeout=10,
        description="lease reaper to requeue",
    )

    reclaimed = _claim(server.api(), key, node_id)
    assert reclaimed
    assert reclaimed[0]["submissionId"] == submission["id"]
    assert reclaimed[0]["claimToken"] != task["claimToken"]


@pytest.mark.judge
def test_lease_attempt_limit_marks_system_error(lease_server):
    server = lease_server
    author, problem, submission, key, node_id, task = _setup(server)

    server.db.execute(
        "UPDATE submissions SET lease_expires_at = %s, attempt_count = 3 WHERE id = %s",
        (settings.now_local() - timedelta(seconds=5), submission["id"]),
    )

    def failed():
        detail = server.api().get(
            f"/api/v1/submissions/{submission['id']}", token=author["token"]
        ).assert_ok()
        return detail if detail["status"] == "SYSTEM_ERROR" else False

    detail = wait_until(failed, timeout=10, description="lease attempt limit to fail")
    assert detail["status"] == "SYSTEM_ERROR"
    assert "多次领取" in (detail.get("judgeMessage") or "")
