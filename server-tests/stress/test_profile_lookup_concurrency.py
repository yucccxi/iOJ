from __future__ import annotations

import statistics
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import register_user, unique
from support.http import ApiClient


CONCURRENCY = 40
ROUNDS = 10


@pytest.mark.stress
def test_profile_lookup_under_concurrency(stress_server):
    server = stress_server
    username = unique("HotProfile")
    user = register_user(server, username=username)
    variants = (username, username.lower(), username.upper(), username.swapcase())
    barrier = threading.Barrier(CONCURRENCY)
    latencies: list[float] = []

    def read_once(_: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            results = []
            started = time.perf_counter()
            for _ in range(ROUNDS):
                by_id = api.get(f"/api/v1/users/by-id/{user['id']}")
                results.append(
                    (
                        by_id.status_code,
                        by_id.data.get("id") if isinstance(by_id.data, dict) else None,
                    )
                )
                for variant in variants:
                    by_username = api.get(f"/api/v1/users/by-username/{variant}")
                    results.append(
                        (
                            by_username.status_code,
                            by_username.data.get("id")
                            if isinstance(by_username.data, dict)
                            else None,
                        )
                    )
            latencies.append((time.perf_counter() - started) / (5 * ROUNDS))
            return results
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        results = [item for group in pool.map(read_once, range(CONCURRENCY)) for item in group]

    failed = [item for item in results if item[0] != 200 or item[1] != user["id"]]
    assert not failed, failed[:10]
    p95 = statistics.quantiles(latencies, n=20)[18] if len(latencies) >= 20 else max(latencies)
    print(
        f"\n[stress] profile lookups requests={len(results)} "
        f"p50={statistics.median(latencies)*1000:.2f}ms p95={p95*1000:.2f}ms"
    )
