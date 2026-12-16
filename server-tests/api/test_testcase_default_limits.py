from __future__ import annotations

import json

import pytest

from support.factories import create_problem, register_user, unique
from support.testcase_archive import make_testcases_archive, upload_archive


@pytest.mark.api
def test_default_testcase_bytes_limit_is_32_mib(default_server):
    server = default_server
    author = register_user(server, username=unique("defaultlimit"))
    problem = create_problem(server, author["token"], title=unique("Default Limit "))
    pid = problem["id"]
    token = author["token"]

    size = 32 * 1024 * 1024
    big_input = "a" * size
    raw_json = json.dumps(
        [{"input": big_input, "output": "ok"}],
        ensure_ascii=False,
        separators=(",", ":"),
    )
    payload = make_testcases_archive([], raw_json=raw_json)
    result = upload_archive(server, token, "PUT", pid, payload).assert_ok()
    assert len(result) == 1
    assert result[0]["inputBytes"] == size
    assert result[0]["outputBytes"] == 2

    # Clean up the large bundle instead of leaving it for the session.
    server.api().delete(f"/api/v1/problems/{pid}", token=token).assert_ok()
