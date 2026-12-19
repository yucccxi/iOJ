from __future__ import annotations

import threading
from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import (
    create_problem,
    create_problem_with_case,
    register_user,
    replace_testcases,
    submit_problem,
    unique,
)
from support.http import ApiClient
from support.testcase_archive import make_testcases_archive, upload_archive


CONCURRENCY = 20
CODE = "#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<'\\n';}\n"


@pytest.mark.stress
def test_concurrent_draft_submissions_do_not_count_until_published(stress_server):
    server = stress_server
    author = register_user(server, username=unique("draftstress"))
    submitter = register_user(server, username=unique("draftstresssub"))
    problem = create_problem(server, author["token"], title=unique("Draft Stress "))
    pid = problem["id"]
    replace_testcases(
        server, author["token"], pid, [{"input": "1 2\n", "output": "3\n"}]
    )

    barrier = threading.Barrier(CONCURRENCY)

    def submit_draft(_: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait(timeout=10)
            return api.post(
                "/api/v1/submissions",
                token=author["token"],
                json={"problemId": pid, "language": "CPP", "code": CODE},
            )
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        responses = list(pool.map(submit_draft, range(CONCURRENCY)))
    assert all(response.status_code == 200 and response.code == 0 for response in responses)
    assert (
        server.api()
        .get(f"/api/v1/problems/{pid}", token=author["token"])
        .assert_ok()["submitCount"]
        == 0
    )

    assert submit_problem(server, author["token"], pid)["status"] == "PUBLISHED"
    barrier = threading.Barrier(CONCURRENCY)

    def submit_published(_: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait(timeout=10)
            return api.post(
                "/api/v1/submissions",
                token=submitter["token"],
                json={"problemId": pid, "language": "CPP", "code": CODE},
            )
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        responses = list(pool.map(submit_published, range(CONCURRENCY)))
    assert all(response.status_code == 200 and response.code == 0 for response in responses)
    detail = server.api().get(f"/api/v1/problems/{pid}").assert_ok()
    assert detail["submitCount"] == CONCURRENCY


@pytest.mark.stress
def test_concurrent_write_attempts_on_published_problem_are_all_rejected(stress_server):
    server = stress_server
    author = register_user(server, username=unique("publisheditstress"))
    problem = create_problem_with_case(
        server, author["token"], title=unique("Published Edit Stress ")
    )
    pid = problem["id"]
    testcases = server.api().get(
        f"/api/v1/problems/{pid}/testcases", token=author["token"]
    ).assert_ok()
    testcase_id = testcases[0]["id"]
    archive = make_testcases_archive([{"input": "9\n", "output": "9\n"}])

    barrier = threading.Barrier(CONCURRENCY)

    def attempt(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait(timeout=10)
            kind = index % 5
            if kind == 0:
                return api.put(
                    f"/api/v1/problems/{pid}",
                    token=author["token"],
                    json={
                        "title": f"changed-{index}",
                        "difficulty": "EASY",
                        "problemType": "STANDARD",
                        "description": "changed",
                    },
                )
            if kind == 1:
                return api.post(
                    f"/api/v1/problems/{pid}/testcases",
                    token=author["token"],
                    json={"input": "2\n", "output": "2\n"},
                )
            if kind == 2:
                return api.delete(
                    f"/api/v1/problems/{pid}/testcases/{testcase_id}",
                    token=author["token"],
                )
            if kind == 3:
                return api.put(
                    f"/api/v1/problems/{pid}/checker",
                    token=author["token"],
                    json={"code": "int main(){return 0;}\n"},
                )
            return upload_archive(server, author["token"], "PUT", pid, archive)
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        responses = list(pool.map(attempt, range(CONCURRENCY)))
    assert all(response.status_code == 409 and response.code == 3006 for response in responses)
    detail = server.api().get(f"/api/v1/problems/{pid}").assert_ok()
    assert detail["title"] == problem["title"]
    remaining = server.api().get(
        f"/api/v1/problems/{pid}/testcases", token=author["token"]
    ).assert_ok()
    assert len(remaining) == 1
    assert remaining[0]["id"] == testcase_id


@pytest.mark.stress
def test_concurrent_status_changes_and_public_reads(stress_server):
    server = stress_server
    author = register_user(server, username=unique("statusstress"))
    problem = create_problem_with_case(
        server, author["token"], title=unique("Status Stress ")
    )
    pid = problem["id"]
    barrier = threading.Barrier(CONCURRENCY * 2)

    def toggle(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait(timeout=10)
            target = "DRAFT" if index % 2 == 0 else "PENDING_REVIEW"
            return api.patch(
                f"/api/v1/problems/{pid}/status",
                token=author["token"],
                json={"status": target},
            )
        finally:
            api.close()

    def read(_: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait(timeout=10)
            return api.get(f"/api/v1/problems/{pid}")
        finally:
            api.close()

    def run(index: int):
        if index < CONCURRENCY:
            return toggle(index)
        return read(index)

    with ThreadPoolExecutor(max_workers=CONCURRENCY * 2) as pool:
        results = list(pool.map(run, range(CONCURRENCY * 2)))
    toggles = results[:CONCURRENCY]
    reads = results[CONCURRENCY:]

    for response in toggles:
        assert response.status_code in (200, 409), response.describe()
        if response.status_code == 409:
            assert response.code == 3006
    for response in reads:
        assert response.status_code in (200, 403), response.describe()
        if response.status_code == 403:
            assert response.code == 3002

    final = server.api().get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()
    assert final["status"] in {"DRAFT", "PUBLISHED"}
    public = server.api().get(f"/api/v1/problems/{pid}")
    if final["status"] == "PUBLISHED":
        assert public.status_code == 200
    else:
        assert public.status_code == 403 and public.code == 3002
