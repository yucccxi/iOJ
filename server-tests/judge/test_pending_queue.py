from __future__ import annotations

import pytest

from support.factories import create_problem_with_case, register_user, submit, unique
from support.ws import JudgeWs


@pytest.mark.judge
def test_pending_queue_dispatches_in_creation_order_without_duplicates(queue_server):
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
    with JudgeWs(server, key, node_id, max_concurrency=5) as ws:
        tasks = [ws.wait_task() for _ in range(5)]
    claimed = [task["submissionId"] for task in tasks]
    assert claimed == submissions
    assert len(claimed) == len(set(claimed))
