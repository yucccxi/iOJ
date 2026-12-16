from __future__ import annotations

import threading
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.http import ApiClient


CONCURRENCY = 10


@pytest.mark.stress
def test_captcha_issue_limit_holds_under_concurrency(captcha_limit_server):
    server = captcha_limit_server
    headers = {"X-Forwarded-For": "203.0.113.90"}
    barrier = threading.Barrier(CONCURRENCY)

    def issue(_: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            return api.post("/api/v1/captcha", json={"purpose": "LOGIN"}, headers=headers)
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        responses = list(pool.map(issue, range(CONCURRENCY)))

    success = [response for response in responses if response.status_code == 200]
    limited = [response for response in responses if response.status_code == 429]
    assert all(response.status_code in {200, 429} for response in responses), [
        response.describe() for response in responses if response.status_code not in {200, 429}
    ]
    assert len(success) + len(limited) == CONCURRENCY
    assert all(response.code == 1006 for response in limited)
    assert len(success) == 1, (
        "captcha issuance minimum interval was violated under concurrency: "
        f"issued {len(success)} challenges with a 2s interval"
    )
    rows = server.db.scalar(
        "SELECT COUNT(*) FROM captcha_challenges WHERE client_ip = %s",
        ("203.0.113.90",),
    )
    assert rows == 1


@pytest.mark.stress
def test_captcha_issue_limit_is_per_ip_under_concurrency(captcha_limit_server):
    server = captcha_limit_server
    barrier = threading.Barrier(CONCURRENCY)

    def issue(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            return api.post(
                "/api/v1/captcha",
                json={"purpose": "LOGIN"},
                headers={"X-Forwarded-For": f"198.51.100.{index + 1}"},
            )
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        responses = list(pool.map(issue, range(CONCURRENCY)))

    assert all(response.status_code == 200 for response in responses), [
        response.describe() for response in responses if response.status_code != 200
    ]
    assert all(response.code == 0 for response in responses)
