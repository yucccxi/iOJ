from __future__ import annotations

import statistics
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import create_problem_with_case, register_user, unique
from support.http import ApiClient


CONCURRENCY = 40
ROUNDS = 5


@pytest.mark.stress
def test_hot_read_endpoints_under_concurrency(stress_server):
    server = stress_server
    author = register_user(stress_server, username=unique("hot"))
    problem = create_problem_with_case(server, author["token"], title=unique("Hot "))
    barrier = threading.Barrier(CONCURRENCY)
    latencies: list[float] = []

    def read_once(_: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            results = []
            started = time.perf_counter()
            for _ in range(ROUNDS):
                results.append(api.get("/api/v1/catalog").status_code)
                results.append(api.get("/api/v1/meta/languages").status_code)
                results.append(api.get(f"/api/v1/problems/{problem['id']}").status_code)
            latencies.append((time.perf_counter() - started) / (3 * ROUNDS))
            return results
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        statuses = [status for group in pool.map(read_once, range(CONCURRENCY)) for status in group]

    assert all(status == 200 for status in statuses), [
        status for status in statuses if status != 200
    ]
    p95 = statistics.quantiles(latencies, n=20)[18] if len(latencies) >= 20 else max(latencies)
    print(
        f"\n[stress] hot reads requests={len(statuses)} "
        f"p50={statistics.median(latencies)*1000:.2f}ms p95={p95*1000:.2f}ms"
    )
