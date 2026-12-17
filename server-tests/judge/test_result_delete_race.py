from __future__ import annotations

import threading
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import (
    create_problem,
    register_user,
    replace_testcases,
    submit,
    unique,
)
from support.http import ApiClient
from support.ws import JudgeWs


ROUNDS = 5


@pytest.mark.judge
@pytest.mark.slow
@pytest.mark.stress
def test_result_report_and_problem_delete_do_not_deadlock(stress_server):
    server = stress_server
    author = register_user(server, username=unique("race"))
    admin = server.login_admin()
    key = server.api().post(
        "/api/v1/admin/judge-keys", token=admin, json={"name": unique("race-key-")}
    ).assert_ok()["key"]
    node_id = unique("race-node-")

    with JudgeWs(server, key, node_id) as ws:
        for _ in range(ROUNDS):
            # Deletion is only allowed for DRAFT problems; a draft with a testcase still accepts
            # author submissions and exercises the result-report/delete lock ordering race.
            problem = create_problem(server, author["token"], title=unique("Race "))
            replace_testcases(
                server,
                author["token"],
                problem["id"],
                [{"input": "1 2\n", "output": "3\n"}],
            )
            submission = submit(server, author["token"], problem["id"])
            task = ws.wait_task()

            barrier = threading.Barrier(2)

            def report():
                barrier.wait()
                ws.result(
                    task,
                    "ACCEPTED",
                    cases=[
                        {
                            "ordinal": 1,
                            "status": "ACCEPTED",
                            "timeUsedMs": 3,
                            "memoryUsedKb": 512,
                        }
                    ],
                )
                return ws.wait_result_ack()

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
                ack = report_future.result()
                delete_response = delete_future.result()

            assert ack["success"] is True or ack["code"] in {1005, 4001}, ack
            assert delete_response.status_code in {200, 404}, delete_response.describe()
            assert delete_response.status_code != 500
            assert server.api().get(f"/api/v1/problems/{problem['id']}").status_code == 404
