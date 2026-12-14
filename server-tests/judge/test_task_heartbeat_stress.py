from __future__ import annotations

import time

import pytest

from support import settings
from support.factories import create_problem_with_case, register_user, submit, unique
from support.server import ServerOptions
from support.ws import JudgeWs

TASKS = 20


def _start_server(server_factory):
    name = unique("heartbeat-stress-")
    return server_factory.start(
        ServerOptions(
            name=name,
            db_name=settings.test_db_name(name.replace("-", "_")),
            initial_lease_ms=1_500,
            lease_scan_interval_ms=100,
            task_heartbeat_interval_ms=200,
            task_heartbeat_lease_ms=2_000,
            setup_max_ms=60_000,
            max_attempts=3,
        )
    )


@pytest.mark.judge
@pytest.mark.stress
def test_many_setup_heartbeats_do_not_requeue(server_factory):
    server = _start_server(server_factory)
    author = register_user(server, username=unique("hbstress"))
    problem = create_problem_with_case(
        server, author["token"], title=unique("Heartbeat Stress ")
    )
    submissions = [submit(server, author["token"], problem["id"]) for _ in range(TASKS)]

    key = server.api().post(
        "/api/v1/admin/judge-keys",
        token=server.login_admin(),
        json={"name": unique("hb-stress-key-")},
    ).assert_ok()["key"]
    node_id = unique("hb-stress-node-")

    with JudgeWs(server, key, node_id, max_concurrency=TASKS) as ws:
        tasks = [ws.wait_task(timeout=20) for _ in range(TASKS)]
        assert {task["submissionId"] for task in tasks} == {
            submission["id"] for submission in submissions
        }

        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline:
            for task in tasks:
                ws.heartbeat(task)
            time.sleep(0.2)

        extra = []
        while True:
            try:
                extra.append(ws.recv(timeout=0.05))
            except TimeoutError:
                break
        assert not [
            message for message in extra if message.get("type") in {"task", "task_cancelled"}
        ], extra

        for submission in submissions:
            detail = server.api().get(
                f"/api/v1/submissions/{submission['id']}", token=author["token"]
            ).assert_ok()
            assert detail["status"] == "JUDGING"

        for task in tasks:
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
        acks = [ws.wait_result_ack(timeout=20) for _ in range(TASKS)]
        assert all(ack["success"] for ack in acks), acks

    for submission in submissions:
        detail = server.api().get(
            f"/api/v1/submissions/{submission['id']}", token=author["token"]
        ).assert_ok()
        assert detail["status"] == "ACCEPTED"
