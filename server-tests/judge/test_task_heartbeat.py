from __future__ import annotations

import pytest
from websockets.exceptions import ConnectionClosedError

from support import settings
from support.factories import create_problem_with_case, register_user, submit, unique
from support.server import Server, ServerOptions
from support.ws import JudgeWs


def _start_server(server_factory, **overrides):
    name = unique("heartbeat-")
    params = {
        "name": name,
        "db_name": settings.test_db_name(name.replace("-", "_")),
        "initial_lease_ms": 1_000,
        "lease_scan_interval_ms": 100,
        "task_heartbeat_interval_ms": 200,
        "task_heartbeat_lease_ms": 1_500,
        "setup_max_ms": 60_000,
        "progress_lease_extra_ms": 0,
        "max_attempts": 3,
    }
    params.update(overrides)
    return server_factory.start(ServerOptions(**params))


def _setup(server: Server, *, time_limit_ms: int = 2000):
    author = register_user(server, username=unique("heartbeat"))
    problem = create_problem_with_case(
        server,
        author["token"],
        title=unique("Heartbeat "),
        time_limit_ms=time_limit_ms,
    )
    submission = submit(server, author["token"], problem["id"])
    key = server.api().post(
        "/api/v1/admin/judge-keys",
        token=server.login_admin(),
        json={"name": unique("heartbeat-key-")},
    ).assert_ok()["key"]
    return author, problem, submission, key, unique("heartbeat-node-")


def _detail(server: Server, author: dict, submission_id: int) -> dict:
    return server.api().get(
        f"/api/v1/submissions/{submission_id}", token=author["token"]
    ).assert_ok()


@pytest.mark.judge
def test_heartbeat_extends_setup_lease(server_factory):
    server = _start_server(server_factory)
    author, problem, submission, key, node_id = _setup(server)

    with JudgeWs(server, key, node_id) as ws:
        assert ws.hello_ack is not None
        assert ws.hello_ack["protocolVersion"] == 7
        assert ws.hello_ack["taskHeartbeatIntervalMs"] == 200

        task = ws.wait_task()
        messages = ws.pump([task], duration=3.0, interval=0.2)

        assert not [
            message for message in messages if message.get("type") == "task_cancelled"
        ], messages
        assert not [
            message
            for message in messages
            if message.get("type") == "task"
            and (message.get("payload") or {}).get("claimToken") != task["claimToken"]
        ], messages
        assert _detail(server, author, submission["id"])["status"] == "JUDGING"

        ws.progress(task, 1, "ACCEPTED")
        ws.result(
            task,
            "ACCEPTED",
            cases=[
                {
                    "ordinal": 1,
                    "status": "ACCEPTED",
                    "timeUsedMs": 1,
                    "memoryUsedKb": 1024,
                    "message": "ok",
                }
            ],
        )
        assert ws.wait_result_ack()["success"] is True

    assert _detail(server, author, submission["id"])["status"] == "ACCEPTED"


@pytest.mark.judge
def test_wrong_claim_token_heartbeat_is_rejected(server_factory):
    server = _start_server(server_factory)
    author, problem, submission, key, node_id = _setup(server)

    with JudgeWs(server, key, node_id) as ws:
        task = ws.wait_task()
        ws.send(
            "task_heartbeat",
            {"submissionId": task["submissionId"], "claimToken": "wrong-token"},
        )

        rejected = ws.wait_cancelled(timeout=5)
        assert rejected["claimToken"] == "wrong-token"
        assert rejected["reason"] == "heartbeat rejected"

        # The wrong heartbeat must not extend the real lease.
        expired = ws.wait_cancelled(timeout=5)
        assert expired["claimToken"] == task["claimToken"]
        assert expired["reason"] == "lease expired"

        reclaimed = ws.wait_task(timeout=5)
        assert reclaimed["submissionId"] == submission["id"]
        assert reclaimed["claimToken"] != task["claimToken"]


@pytest.mark.judge
def test_heartbeat_after_first_progress_is_ignored(server_factory):
    server = _start_server(
        server_factory,
        initial_lease_ms=500,
        task_heartbeat_lease_ms=2_000,
        progress_lease_multiplier=0.1,
        progress_lease_extra_ms=0,
    )
    author, problem, submission, key, node_id = _setup(server, time_limit_ms=2000)

    with JudgeWs(server, key, node_id) as ws:
        task = ws.wait_task()
        ws.progress(task, 1, "ACCEPTED")

        # Initial lease is 500ms. If post-progress heartbeats were honoured, the task would stay
        # alive for the 2s heartbeat lease; the reaper must still cancel it within this window.
        messages = ws.pump([task], duration=1.2, interval=0.1)
        cancelled = [
            message
            for message in messages
            if message.get("type") == "task_cancelled"
            and (message.get("payload") or {}).get("claimToken") == task["claimToken"]
        ]
        assert cancelled, messages


@pytest.mark.judge
def test_setup_cap_rejects_heartbeats(server_factory):
    server = _start_server(
        server_factory,
        initial_lease_ms=500,
        task_heartbeat_lease_ms=500,
        setup_max_ms=1_500,
        task_heartbeat_interval_ms=100,
    )
    author, problem, submission, key, node_id = _setup(server)

    with JudgeWs(server, key, node_id) as ws:
        task = ws.wait_task()
        messages = ws.pump([task], duration=2.5, interval=0.1)
        rejected = [
            message
            for message in messages
            if message.get("type") == "task_cancelled"
            and (message.get("payload") or {}).get("reason") == "heartbeat rejected"
        ]
        assert rejected, messages


@pytest.mark.judge
def test_malformed_heartbeat_is_ignored(server_factory):
    server = _start_server(server_factory)
    author, problem, submission, key, node_id = _setup(server)

    with JudgeWs(server, key, node_id) as ws:
        task = ws.wait_task()
        ws.send("task_heartbeat", {})

        # No direct response to a malformed heartbeat; the normal lease still expires.
        expired = ws.wait_cancelled(timeout=5)
        assert expired["claimToken"] == task["claimToken"]
        assert expired["reason"] == "lease expired"


@pytest.mark.judge
def test_heartbeat_with_cross_task_token_is_rejected(server_factory):
    server = _start_server(server_factory)
    author, problem, submission, key, node_id = _setup(server)
    second = submit(server, author["token"], problem["id"])

    with JudgeWs(server, key, node_id, max_concurrency=2) as ws:
        first_task = ws.wait_task()
        second_task = ws.wait_task()

        ws.send(
            "task_heartbeat",
            {
                "submissionId": first_task["submissionId"],
                "claimToken": second_task["claimToken"],
            },
        )
        rejected = ws.wait_cancelled(timeout=5)
        assert rejected["submissionId"] == first_task["submissionId"]
        assert rejected["claimToken"] == second_task["claimToken"]
        assert rejected["reason"] == "heartbeat rejected"
        assert second["id"] == second_task["submissionId"]


@pytest.mark.judge
def test_v6_hello_is_rejected(server_factory):
    server = _start_server(server_factory)
    author, problem, submission, key, node_id = _setup(server)

    ws = JudgeWs(server, key, node_id)
    ws.connect()
    try:
        ws.hello(protocol_version=6)
        with pytest.raises(ConnectionClosedError) as closed:
            ws.recv(timeout=5)
        assert "协议版本不匹配" in str(closed.value)
    finally:
        ws.close()
