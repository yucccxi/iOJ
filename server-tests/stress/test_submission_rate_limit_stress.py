from __future__ import annotations

import statistics
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import create_problem_with_case, register_user, unique
from support.http import ApiClient

CONCURRENCY = 50
CONCURRENT_USERS = 20
ADMIN_CONCURRENCY = 30
CODE = "#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<'\\n';}\n"


def _print_latency(label: str, latencies: list[float], responses: list) -> None:
    p95 = statistics.quantiles(latencies, n=20)[18] if len(latencies) >= 20 else max(latencies)
    print(
        f"\n[stress] {label} requests={len(responses)} "
        f"p50={statistics.median(latencies)*1000:.1f}ms p95={p95*1000:.1f}ms"
    )


@pytest.mark.stress
@pytest.mark.slow
def test_same_user_concurrent_submissions_allow_only_one(submission_rate_limit_stress_server):
    server = submission_rate_limit_stress_server
    author = register_user(server, username=unique("rls_author"))
    submitter = register_user(server, username=unique("rls_user"))
    problem = create_problem_with_case(server, author["token"], title=unique("RLStress "))
    problem_id = problem["id"]
    token = submitter["token"]

    barrier = threading.Barrier(CONCURRENCY)

    def submit_once(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            started = time.perf_counter()
            response = api.post(
                "/api/v1/submissions",
                token=token,
                json={
                    "problemId": problem_id,
                    "language": "CPP",
                    "code": f"{CODE}\n// {index}\n",
                },
            )
            return response, time.perf_counter() - started
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        results = list(pool.map(submit_once, range(CONCURRENCY)))

    responses = [response for response, _ in results]
    latencies = [latency for _, latency in results]
    successes = [
        response for response in responses if response.status_code == 200 and response.code == 0
    ]
    rejections = [
        response
        for response in responses
        if response.status_code == 429 and response.code == 1006
    ]
    assert len(successes) == 1, [
        response.describe() for response in responses if response.status_code != 429
    ]
    assert len(rejections) == CONCURRENCY - 1, [
        response.describe() for response in responses if response.status_code != 429
    ]
    assert server.db is not None
    count = server.db.scalar(
        "SELECT COUNT(*) FROM submissions WHERE user_id = %s AND problem_id = %s",
        (submitter["id"], problem_id),
    )
    assert count == 1
    _print_latency("same-user submission rate limit", latencies, responses)


@pytest.mark.stress
def test_different_users_concurrent_submissions_are_independent(submission_rate_limit_stress_server):
    server = submission_rate_limit_stress_server
    author = register_user(server, username=unique("rls_multi_author"))
    users = [
        register_user(server, username=unique(f"rls_multi_{index}_"))
        for index in range(CONCURRENT_USERS)
    ]
    problem = create_problem_with_case(server, author["token"], title=unique("RLMulti "))
    problem_id = problem["id"]

    barrier = threading.Barrier(CONCURRENT_USERS)

    def submit_once(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            started = time.perf_counter()
            response = api.post(
                "/api/v1/submissions",
                token=users[index]["token"],
                json={
                    "problemId": problem_id,
                    "language": "CPP",
                    "code": f"{CODE}\n// {index}\n",
                },
            )
            return response, time.perf_counter() - started
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENT_USERS) as pool:
        results = list(pool.map(submit_once, range(CONCURRENT_USERS)))

    responses = [response for response, _ in results]
    latencies = [latency for _, latency in results]
    assert all(
        response.status_code == 200 and response.code == 0 for response in responses
    ), [response.describe() for response in responses if response.status_code != 200]
    assert server.db is not None
    count = server.db.scalar(
        "SELECT COUNT(*) FROM submissions WHERE problem_id = %s", (problem_id,)
    )
    assert count == CONCURRENT_USERS
    _print_latency("per-user independent submissions", latencies, responses)


@pytest.mark.stress
def test_admin_concurrent_submissions_are_exempt(submission_rate_limit_stress_server):
    server = submission_rate_limit_stress_server
    author = register_user(server, username=unique("rls_admin_author"))
    problem = create_problem_with_case(server, author["token"], title=unique("RLAdmin "))
    problem_id = problem["id"]
    admin_token = server.login_admin()

    barrier = threading.Barrier(ADMIN_CONCURRENCY)

    def submit_once(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            started = time.perf_counter()
            response = api.post(
                "/api/v1/submissions",
                token=admin_token,
                json={
                    "problemId": problem_id,
                    "language": "CPP",
                    "code": f"{CODE}\n// {index}\n",
                },
            )
            return response, time.perf_counter() - started
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=ADMIN_CONCURRENCY) as pool:
        results = list(pool.map(submit_once, range(ADMIN_CONCURRENCY)))

    responses = [response for response, _ in results]
    latencies = [latency for _, latency in results]
    assert all(
        response.status_code == 200 and response.code == 0 for response in responses
    ), [response.describe() for response in responses if response.status_code != 200]
    assert server.db is not None
    count = server.db.scalar(
        "SELECT COUNT(*) FROM submissions WHERE problem_id = %s", (problem_id,)
    )
    assert count == ADMIN_CONCURRENCY
    _print_latency("admin-exempt submissions", latencies, responses)
