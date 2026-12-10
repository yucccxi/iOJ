from __future__ import annotations

import threading
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.http import ApiClient


CONCURRENCY = 10


@pytest.mark.stress
def test_captcha_issue_limit_holds_under_concurrency(captcha_limit_server):
    server = captcha_limit_server
    server.db.execute("DELETE FROM captcha_challenges")
    barrier = threading.Barrier(CONCURRENCY)

    def issue(_: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            return api.post("/api/v1/captcha", json={"purpose": "LOGIN"})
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
    assert len(success) == 2, (
        "captcha issuance limit was violated under concurrency: "
        f"issued {len(success)} challenges with limit 2"
    )
