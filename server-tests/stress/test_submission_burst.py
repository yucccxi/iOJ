from __future__ import annotations

import statistics
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    unique,
)
from support.http import ApiClient


CONCURRENCY = 50


@pytest.mark.stress
@pytest.mark.slow
def test_concurrent_submission_burst(stress_server):
    server = stress_server
    author = register_user(server, username=unique("burst"))
    problem = create_problem_with_case(server, author["token"], title=unique("Burst "))
    barrier = threading.Barrier(CONCURRENCY)
    latencies: list[float] = []

    def submit_once(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            started = time.perf_counter()
            response = api.post(
                "/api/v1/submissions",
                token=author["token"],
                json={
                    "problemId": problem["id"],
                    "language": "CPP",
                    "code": f"int main(){{return {index};}}\n",
                },
            )
            latencies.append(time.perf_counter() - started)
            return response
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        responses = list(pool.map(submit_once, range(CONCURRENCY)))

    assert all(response.status_code == 200 for response in responses), [
        response.describe() for response in responses if response.status_code != 200
    ]
    assert all(response.code == 0 for response in responses)
    assert len({response.data["id"] for response in responses}) == CONCURRENCY

    count = server.db.scalar(
        "SELECT COUNT(*) FROM submissions WHERE problem_id = %s", (problem["id"],)
    )
    assert count == CONCURRENCY

    statuses = server.db.query(
        "SELECT status, COUNT(*) AS n FROM submissions WHERE problem_id = %s GROUP BY status",
        (problem["id"],),
    )
    assert {row["status"]: row["n"] for row in statuses}.get("PENDING") == CONCURRENCY

    p95 = statistics.quantiles(latencies, n=20)[18] if len(latencies) >= 20 else max(latencies)
    print(
        f"\n[stress] submissions={CONCURRENCY} "
        f"p50={statistics.median(latencies)*1000:.1f}ms p95={p95*1000:.1f}ms"
    )
