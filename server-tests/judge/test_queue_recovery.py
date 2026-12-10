from __future__ import annotations

from datetime import timedelta

import pytest

from support import settings
from support import settings
from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)
from support.server import ServerOptions


ALL_LANGUAGES = ["JAVA", "CPP", "C", "PYTHON3"]


def _claim(server, key: str, node_id: str):
    return server.api().post(
        "/internal/judge/tasks/claim",
        token=key,
        json={
            "nodeId": node_id,
            "maxTasks": 1,
            "languages": ALL_LANGUAGES,
            "protocolVersion": 5,
        },
    ).assert_ok()["tasks"]


def _heartbeat(server, key: str, node_id: str):
    server.api().post(
        "/internal/judge/nodes/heartbeat",
        token=key,
        json={
            "nodeId": node_id,
            "hostname": "recovery-host",
            "version": "0.0.1",
            "languages": ALL_LANGUAGES,
            "maxConcurrency": 1,
            "runningTasks": 0,
            "isolateVersion": "test",
        },
    ).assert_ok()


@pytest.mark.judge
def test_pending_submission_survives_server_restart(server_factory):
    server = server_factory.start(
        ServerOptions(name="queue-recovery", db_name=settings.test_db_name("queue_recovery"))
    )
    author = register_user(server, username=unique("recover"))
    problem = create_problem_with_case(server, author["token"], title=unique("Recover "))
    submission = submit(server, author["token"], problem["id"])
    key = server.api().post(
        "/api/v1/admin/judge-keys",
        token=server.login_admin(),
        json={"name": unique("recover-key-")},
    ).assert_ok()["key"]

    server.stop()
    server.start(reuse_database=True)

    node_id = unique("recover-node-")
    _heartbeat(server, key, node_id)
    tasks = _claim(server, key, node_id)
    assert tasks
    assert tasks[0]["submissionId"] == submission["id"]


@pytest.mark.judge
def test_expired_judging_lease_is_recovered_on_startup(server_factory):
    server = server_factory.start(
        ServerOptions(name="queue-recovery-judging", db_name=settings.test_db_name("queue_recovery_judging"))
    )
    author = register_user(server, username=unique("recoverj"))
    problem = create_problem_with_case(server, author["token"], title=unique("Recover J "))
    submission = submit(server, author["token"], problem["id"])
    key = server.api().post(
        "/api/v1/admin/judge-keys",
        token=server.login_admin(),
        json={"name": unique("recoverj-key-")},
    ).assert_ok()["key"]
    node_id = unique("recoverj-node-")
    _heartbeat(server, key, node_id)
    task = _claim(server, key, node_id)[0]
    assert task["submissionId"] == submission["id"]

    server.db.execute(
        "UPDATE submissions SET lease_expires_at = %s WHERE id = %s",
        (settings.now_local() - timedelta(seconds=5), submission["id"]),
    )
    server.stop()
    server.start(reuse_database=True)

    # A judge key is bound to one node id; a restarted agent keeps its node id.
    _heartbeat(server, key, node_id)
    tasks = _claim(server, key, node_id)
    assert tasks
    assert tasks[0]["submissionId"] == submission["id"]
    assert tasks[0]["claimToken"] != task["claimToken"]
