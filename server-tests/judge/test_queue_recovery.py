from __future__ import annotations

import pytest

from support import settings
from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)
from support.server import ServerOptions
from support.ws import JudgeWs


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
    with JudgeWs(server, key, node_id) as ws:
        tasks = [ws.wait_task()]
    assert tasks[0]["submissionId"] == submission["id"]


@pytest.mark.judge
def test_all_judging_rows_are_recovered_on_startup(server_factory):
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

    with JudgeWs(server, key, node_id) as ws:
        task = ws.wait_task()
        assert task["submissionId"] == submission["id"]

    server.stop()
    # Simulate a crashed server that left the row JUDGING. The WebSocket lease is gone.
    server.db.execute(
        "UPDATE submissions SET status = 'JUDGING', claim_token = 'stale-token', attempt_count = 1 WHERE id = %s",
        (submission["id"],),
    )
    server.start(reuse_database=True)

    with JudgeWs(server, key, node_id) as ws:
        reclaimed = ws.wait_task()
    assert reclaimed["submissionId"] == submission["id"]
    assert reclaimed["claimToken"] != "stale-token"
