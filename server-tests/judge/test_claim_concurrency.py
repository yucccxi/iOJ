from __future__ import annotations

from contextlib import ExitStack

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)
from support.ws import JudgeWs


WORKERS = 20


@pytest.mark.judge
@pytest.mark.slow
@pytest.mark.stress
def test_concurrent_connections_never_receive_the_same_submission_twice(stress_server):
    server = stress_server
    author = register_user(server, username=unique("claim"))
    problem = create_problem_with_case(server, author["token"], title=unique("Claim "))
    submissions = {
        submit(server, author["token"], problem["id"])["id"]
        for _ in range(WORKERS)
    }
    assert len(submissions) == WORKERS

    admin = server.login_admin()
    with ExitStack() as stack:
        clients: list[JudgeWs] = []
        for index in range(WORKERS):
            node_id = f"claim-node-{index}-{unique('')}"
            key = server.api().post(
                "/api/v1/admin/judge-keys", token=admin, json={"name": node_id}
            ).assert_ok()["key"]
            ws = stack.enter_context(JudgeWs(server, key, node_id))
            clients.append(ws)

        tasks = [ws.wait_task(timeout=20) for ws in clients]
        claimed_ids = [task["submissionId"] for task in tasks]
        assert len(claimed_ids) == len(set(claimed_ids)), "duplicate claim"
        assert set(claimed_ids) == submissions
        assert len(claimed_ids) == len(submissions)

        # No task may remain in PENDING; all are owned by one claim.
        statuses = server.db.query(
            "SELECT status, COUNT(*) AS n FROM submissions WHERE id IN (%s) GROUP BY status"
            % ",".join(["%s"] * len(submissions)),
            tuple(submissions),
        )
        counts = {row["status"]: row["n"] for row in statuses}
        assert counts.get("JUDGING") == WORKERS, counts
