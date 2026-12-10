from __future__ import annotations

import threading
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)
from support.http import ApiClient


ALL_LANGUAGES = ["JAVA", "CPP", "C", "PYTHON3"]
WORKERS = 20


@pytest.mark.judge
@pytest.mark.slow
def test_concurrent_claims_never_return_the_same_submission_twice(stress_server):
    server = stress_server
    author = register_user(server, username=unique("claim"))
    problem = create_problem_with_case(server, author["token"], title=unique("Claim "))
    submissions = {
        submit(server, author["token"], problem["id"])["id"]
        for _ in range(WORKERS)
    }
    assert len(submissions) == WORKERS

    admin = server.login_admin()
    consumers: list[tuple[str, str]] = []
    for index in range(WORKERS):
        node_id = f"claim-node-{index}-{unique('')}"
        key = server.api().post(
            "/api/v1/admin/judge-keys", token=admin, json={"name": node_id}
        ).assert_ok()["key"]
        server.api().post(
            "/internal/judge/nodes/heartbeat",
            token=key,
            json={
                "nodeId": node_id,
                "hostname": "claim-host",
                "version": "0.0.1",
                "languages": ALL_LANGUAGES,
                "maxConcurrency": 1,
                "runningTasks": 0,
                "isolateVersion": "test",
            },
        ).assert_ok()
        consumers.append((key, node_id))

    barrier = threading.Barrier(WORKERS)
    claimed: list[dict] = []

    def worker(key: str, node_id: str) -> list[dict]:
        api = ApiClient(server.base_url)
        barrier.wait()
        result: list[dict] = []
        try:
            for _ in range(5):
                tasks = api.post(
                    "/internal/judge/tasks/claim",
                    token=key,
                    json={
                        "nodeId": node_id,
                        "maxTasks": 1,
                        "languages": ALL_LANGUAGES,
                        "protocolVersion": 5,
                    },
                ).assert_ok()["tasks"]
                if not tasks:
                    break
                result.extend(tasks)
        finally:
            api.close()
        return result

    with ThreadPoolExecutor(max_workers=WORKERS) as pool:
        futures = [pool.submit(worker, key, node) for key, node in consumers]
        for future in futures:
            claimed.extend(future.result())

    claimed_ids = [task["submissionId"] for task in claimed]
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
