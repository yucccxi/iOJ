from __future__ import annotations

import statistics
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
)
from support.http import ApiClient


CONCURRENCY = 40
ROUNDS = 5
CODE = "// " + "x" * 60000 + "\nint main(){return 0;}\n"


@pytest.mark.stress
def test_large_code_detail_is_public_under_concurrency(stress_server):
    server = stress_server
    author = register_user(server, username=unique("pubstress"))
    problem = create_problem_with_case(
        server, author["token"], title=unique("Public Stress ")
    )
    submission = submit(
        server, author["token"], problem["id"], language="CPP", code=CODE
    )
    submission_id = submission["id"]
    assert submission["code"] == CODE

    barrier = threading.Barrier(CONCURRENCY)
    latencies: list[float] = []

    def read_once(_: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            started = time.perf_counter()
            for _ in range(ROUNDS):
                response = api.get(f"/api/v1/submissions/{submission_id}")
                assert response.status_code == 200, response.describe()
                detail = response.data
                assert detail["code"] == CODE
                assert detail["cases"] == []
            latencies.append((time.perf_counter() - started) / ROUNDS)
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        list(pool.map(read_once, range(CONCURRENCY)))

    p95 = (
        statistics.quantiles(latencies, n=20)[18]
        if len(latencies) >= 20
        else max(latencies)
    )
    print(
        f"\n[stress] public submission detail requests={CONCURRENCY * ROUNDS} "
        f"code_bytes={len(CODE)} "
        f"p50={statistics.median(latencies) * 1000:.2f}ms "
        f"p95={p95 * 1000:.2f}ms"
    )
