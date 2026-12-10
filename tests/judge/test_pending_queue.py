from __future__ import annotations

import pytest

from support.factories import create_problem_with_case, register_user, submit, unique


ALL_LANGUAGES = ["JAVA", "CPP", "C", "PYTHON3"]


@pytest.mark.judge
def test_pending_queue_claims_in_creation_order_without_duplicates(queue_server):
    server = queue_server
    author = register_user(server, username=unique("queue"))
    problem = create_problem_with_case(server, author["token"], title=unique("Queue "))
    submissions = [
        submit(server, author["token"], problem["id"])["id"] for _ in range(5)
    ]

    admin = server.login_admin()
    key = server.api().post(
        "/api/v1/admin/judge-keys", token=admin, json={"name": unique("queue-key-")}
    ).assert_ok()["key"]
    node_id = unique("queue-node-")
    server.api().post(
        "/internal/judge/nodes/heartbeat",
        token=key,
        json={
            "nodeId": node_id,
            "hostname": "queue-host",
            "version": "0.0.1",
            "languages": ALL_LANGUAGES,
            "maxConcurrency": 5,
            "runningTasks": 0,
            "isolateVersion": "test",
        },
    ).assert_ok()

    tasks = server.api().post(
        "/internal/judge/tasks/claim",
        token=key,
        json={
            "nodeId": node_id,
            "maxTasks": 5,
            "languages": ALL_LANGUAGES,
            "protocolVersion": 5,
        },
    ).assert_ok()["tasks"]
    claimed = [task["submissionId"] for task in tasks]
    assert claimed == submissions
    assert len(claimed) == len(set(claimed))
