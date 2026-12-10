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
ROUNDS = 5


@pytest.mark.judge
@pytest.mark.slow
def test_result_report_and_problem_delete_do_not_deadlock(stress_server):
    server = stress_server
    author = register_user(server, username=unique("race"))
    admin = server.login_admin()
    key = server.api().post(
        "/api/v1/admin/judge-keys", token=admin, json={"name": unique("race-key-")}
    ).assert_ok()["key"]
    node_id = unique("race-node-")
    server.api().post(
        "/internal/judge/nodes/heartbeat",
        token=key,
        json={
            "nodeId": node_id,
            "hostname": "race-host",
            "version": "0.0.1",
            "languages": ALL_LANGUAGES,
            "maxConcurrency": 1,
            "runningTasks": 0,
            "isolateVersion": "test",
        },
    ).assert_ok()

    for _ in range(ROUNDS):
        problem = create_problem_with_case(
            server, author["token"], title=unique("Race ")
        )
        submission = submit(server, author["token"], problem["id"])
        task = server.api().post(
            "/internal/judge/tasks/claim",
            token=key,
            json={
                "nodeId": node_id,
                "maxTasks": 1,
                "languages": ALL_LANGUAGES,
                "protocolVersion": 5,
            },
        ).assert_ok()["tasks"][0]
        assert task["submissionId"] == submission["id"]

        result_body = {
            "claimToken": task["claimToken"],
            "status": "ACCEPTED",
            "timeUsedMs": 3,
            "memoryUsedKb": 512,
            "cases": [
                {
                    "ordinal": 1,
                    "status": "ACCEPTED",
                    "timeUsedMs": 3,
                    "memoryUsedKb": 512,
                }
            ],
        }
        barrier = threading.Barrier(2)

        def report():
            api = ApiClient(server.base_url)
            try:
                barrier.wait()
                return api.post(
                    f"/internal/judge/tasks/{submission['id']}/result",
                    token=key,
                    json=result_body,
                )
            finally:
                api.close()

        def remove():
            api = ApiClient(server.base_url)
            try:
                barrier.wait()
                return api.delete(
                    f"/api/v1/problems/{problem['id']}", token=author["token"]
                )
            finally:
                api.close()

        with ThreadPoolExecutor(max_workers=2) as pool:
            report_future = pool.submit(report)
            delete_future = pool.submit(remove)
            report_response = report_future.result()
            delete_response = delete_future.result()

        assert report_response.status_code in {200, 404, 409}, report_response.describe()
        assert delete_response.status_code in {200, 404}, delete_response.describe()
        assert report_response.status_code != 500
        assert delete_response.status_code != 500
        assert server.api().get(f"/api/v1/problems/{problem['id']}").status_code == 404
