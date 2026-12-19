from __future__ import annotations

import threading
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import (
    create_problem,
    register_user,
    replace_testcases,
    unique,
)
from support.http import ApiClient

CODE_A = "int main() { return 0; }\n"
CODE_B = "int main() { return 1; }\n"


def _put_problem(api: ApiClient, token: str, pid: int, problem_type: str):
    return api.put(
        f"/api/v1/problems/{pid}",
        token=token,
        json={
            "title": "concurrent type switch",
            "difficulty": "EASY",
            "problemType": problem_type,
            "description": "x",
        },
    )


@pytest.mark.stress
def test_concurrent_type_switch_and_source_uploads_preserve_invariant(stress_server):
    server = stress_server
    author = register_user(server, username=unique("typeconcur"))
    token = author["token"]
    problem = create_problem(
        server, token, title=unique("Type Concurrency "), problem_type="INTERACTIVE"
    )
    pid = problem["id"]
    server.api().put(
        f"/api/v1/problems/{pid}/interactor", token=token, json={"code": CODE_A}
    ).assert_ok()

    workers = 18
    barrier = threading.Barrier(workers)

    def work(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait(timeout=10)
            if index % 3 == 0:
                return ("switch", _put_problem(api, token, pid, "STANDARD"))
            if index % 3 == 1:
                return (
                    "interactor",
                    api.put(
                        f"/api/v1/problems/{pid}/interactor",
                        token=token,
                        json={"code": CODE_B},
                    ),
                )
            return (
                "checker",
                api.put(
                    f"/api/v1/problems/{pid}/checker",
                    token=token,
                    json={"code": CODE_A},
                ),
            )
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=workers) as pool:
        results = list(pool.map(work, range(workers)))

    for kind, response in results:
        if kind == "switch":
            response.assert_error(1005, status=409)
        elif kind == "interactor":
            response.assert_ok()
        else:
            response.assert_error(1005, status=409)

    detail = server.api().get(f"/api/v1/problems/{pid}", token=token).assert_ok()
    assert detail["problemType"] == "INTERACTIVE"
    assert detail["hasInteractor"] is True
    assert detail["hasChecker"] is False
    assert server.api().get(f"/api/v1/problems/{pid}/checker", token=token).assert_ok()[
        "code"
    ] == ""
    assert server.api().get(
        f"/api/v1/problems/{pid}/interactor", token=token
    ).assert_ok()["code"] in (CODE_A, CODE_B)


@pytest.mark.stress
def test_concurrent_clear_then_type_switch_is_serialized(stress_server):
    server = stress_server
    author = register_user(server, username=unique("clearswitch"))
    token = author["token"]
    rounds = 5
    for _ in range(rounds):
        problem = create_problem(
            server, token, title=unique("Clear Switch "), problem_type="INTERACTIVE"
        )
        pid = problem["id"]
        server.api().put(
            f"/api/v1/problems/{pid}/interactor", token=token, json={"code": CODE_A}
        ).assert_ok()
        barrier = threading.Barrier(2)

        def clear():
            api = ApiClient(server.base_url)
            try:
                barrier.wait(timeout=10)
                return api.put(
                    f"/api/v1/problems/{pid}/interactor",
                    token=token,
                    json={"code": ""},
                )
            finally:
                api.close()

        def switch():
            api = ApiClient(server.base_url)
            try:
                barrier.wait(timeout=10)
                return _put_problem(api, token, pid, "STANDARD")
            finally:
                api.close()

        with ThreadPoolExecutor(max_workers=2) as pool:
            f1 = pool.submit(clear)
            f2 = pool.submit(switch)
            clear_response = f1.result()
            switch_response = f2.result()
        clear_response.assert_ok()
        assert switch_response.status_code in (200, 409)
        if switch_response.status_code == 409:
            switch_response.assert_error(1005, status=409)
        detail = server.api().get(f"/api/v1/problems/{pid}", token=token).assert_ok()
        assert detail["hasChecker"] is False
        if detail["problemType"] == "STANDARD":
            assert detail["hasInteractor"] is False
            assert switch_response.status_code == 200
        else:
            assert detail["problemType"] == "INTERACTIVE"
            assert switch_response.status_code == 409
        assert server.api().get(
            f"/api/v1/problems/{pid}/interactor", token=token
        ).assert_ok()["code"] == ""


@pytest.mark.stress
def test_concurrent_publish_and_clear_interactor_never_publishes_without_source(
    stress_server,
):
    server = stress_server
    author = register_user(server, username=unique("pubclear"))
    token = author["token"]
    admin = server.login_admin()
    for round_index in range(6):
        problem = create_problem(
            server, token, title=unique("Publish Clear "), problem_type="INTERACTIVE"
        )
        pid = problem["id"]
        replace_testcases(server, token, pid, [{"input": "1\n", "output": "x\n"}])
        server.api().put(
            f"/api/v1/problems/{pid}/interactor", token=token, json={"code": CODE_A}
        ).assert_ok()
        barrier = threading.Barrier(2)

        def clear():
            api = ApiClient(server.base_url)
            try:
                barrier.wait(timeout=10)
                return api.put(
                    f"/api/v1/problems/{pid}/interactor", token=token, json={"code": ""}
                )
            finally:
                api.close()

        def publish():
            api = ApiClient(server.base_url)
            try:
                barrier.wait(timeout=10)
                if round_index % 2 == 0:
                    return api.patch(
                        f"/api/v1/problems/{pid}/status",
                        token=token,
                        json={"status": "PENDING_REVIEW"},
                    )
                return api.patch(
                    f"/api/v1/admin/problems/{pid}/status",
                    token=admin,
                    json={"status": "PUBLISHED"},
                )
            finally:
                api.close()

        with ThreadPoolExecutor(max_workers=2) as pool:
            f1 = pool.submit(clear)
            f2 = pool.submit(publish)
            clear_response = f1.result()
            publish_response = f2.result()
        assert publish_response.status_code in (200, 400)
        detail = server.api().get(f"/api/v1/problems/{pid}", token=token).assert_ok()
        if publish_response.status_code == 200:
            assert detail["status"] == "PUBLISHED"
            assert detail["hasInteractor"] is True
            clear_response.assert_error(3006, status=409)
            # Clearing after publish must be rejected by the draft lock.
            server.api().put(
                f"/api/v1/problems/{pid}/interactor", token=token, json={"code": ""}
            ).assert_error(3006, status=409)
        else:
            publish_response.assert_error(3007, status=400)
            assert detail["status"] == "DRAFT"
            assert detail["hasInteractor"] is False
            clear_response.assert_ok()
