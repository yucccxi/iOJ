from __future__ import annotations

import json
import threading
from concurrent.futures import ThreadPoolExecutor

import pytest

from support import settings
from support.factories import create_problem, register_user, unique
from support.http import ApiClient
from support.proc import wait_until
from support.server import ServerOptions
from support.testcase_archive import archive_path, make_testcases_archive, upload_archive

CONCURRENCY = 14
READERS = 6


@pytest.fixture(scope="module")
def archive_stress_server(server_factory):
    return server_factory.start(
        ServerOptions(
            name="archive-stress",
            db_name=settings.test_db_name("archive_stress"),
            max_testcase_bytes=2048,
            max_testcases=30,
            max_testcase_archive_bytes=64 * 1024,
            max_testcase_json_bytes=128 * 1024,
            max_testcase_import_concurrency=8,
        )
    )


def _fresh_problem(server, prefix: str):
    author = register_user(server, username=unique("arcstress"))
    problem = create_problem(server, author["token"], title=unique(prefix))
    return author, problem


def _upload(server, token: str, method: str, pid: int, cases: list[dict[str, str]]):
    return upload_archive(server, token, method, pid, make_testcases_archive(cases))


def _manifest_bundles(server, pid: int) -> set[str]:
    manifest_path = server.run_dir / "testcases" / str(pid) / "manifest.json"
    if not manifest_path.exists():
        return set()
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    return {entry["bundle"] for entry in manifest.get("testcases", [])}


def _assert_disk_consistent(server, pid: int) -> None:
    problem_dir = server.run_dir / "testcases" / str(pid)
    if not problem_dir.exists():
        return
    disk = {path.name for path in problem_dir.glob("*.zip")}
    assert disk == _manifest_bundles(server, pid)
    staging = server.run_dir / "testcases" / ".staging"
    assert not staging.exists() or list(staging.iterdir()) == []


@pytest.mark.stress
def test_archive_concurrent_appends_and_reads(archive_stress_server):
    server = archive_stress_server
    author, problem = _fresh_problem(server, "Archive Stress Append ")
    pid = problem["id"]
    token = author["token"]
    _upload(server, token, "PUT", pid, [{"input": "seed", "output": "seed"}])

    stop_readers = threading.Event()
    reader_errors: list[BaseException] = []
    observed_counts: list[int] = []

    def reader() -> None:
        api = ApiClient(server.base_url)
        try:
            while not stop_readers.is_set():
                response = api.get(f"/api/v1/problems/{pid}/testcases", token=token)
                assert response.status_code == 200, response.describe()
                summaries = response.assert_ok()
                observed_counts.append(len(summaries))
                assert 1 <= len(summaries) <= 1 + CONCURRENCY * 2
                assert [item["ordinal"] for item in summaries] == sorted(
                    item["ordinal"] for item in summaries
                )
                for item in summaries[:2]:
                    detail = api.get(
                        f"/api/v1/problems/{pid}/testcases/{item['id']}", token=token
                    )
                    assert detail.status_code == 200, detail.describe()
        except BaseException as exc:  # noqa: BLE001
            reader_errors.append(exc)
        finally:
            api.close()

    reader_threads = [threading.Thread(target=reader) for _ in range(READERS)]
    for thread in reader_threads:
        thread.start()

    barrier = threading.Barrier(CONCURRENCY)

    def append(index: int):
        api = ApiClient(server.base_url)
        try:
            barrier.wait()
            payload = make_testcases_archive(
                [
                    {"input": f"{index}-a", "output": f"{index}-a"},
                    {"input": f"{index}-b", "output": f"{index}-b"},
                ]
            )
            return upload_archive(server, token, "POST", pid, payload)
        finally:
            api.close()

    try:
        with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
            responses = list(pool.map(append, range(CONCURRENCY)))
    finally:
        stop_readers.set()
        for thread in reader_threads:
            thread.join()

    assert not reader_errors, reader_errors
    assert all(response.status_code == 200 for response in responses), [
        response.describe() for response in responses if response.status_code != 200
    ]
    final = server.api().get(
        f"/api/v1/problems/{pid}/testcases", token=token
    ).assert_ok()
    assert len(final) == 1 + CONCURRENCY * 2
    assert [item["ordinal"] for item in final] == list(range(1, len(final) + 1))
    assert len({item["id"] for item in final}) == len(final)
    assert max(observed_counts) <= len(final)
    _assert_disk_consistent(server, pid)


@pytest.mark.stress
def test_archive_concurrent_limit_and_mixed_mutations(archive_stress_server):
    server = archive_stress_server
    author, problem = _fresh_problem(server, "Archive Stress Limit ")
    pid = problem["id"]
    token = author["token"]

    total_tasks = 20
    barrier = threading.Barrier(total_tasks)

    def append_two(index: int):
        barrier.wait()
        response = _upload(
            server,
            token,
            "POST",
            pid,
            [{"input": f"{index}-1", "output": "x"}, {"input": f"{index}-2", "output": "y"}],
        )
        return response

    with ThreadPoolExecutor(max_workers=total_tasks) as pool:
        responses = list(pool.map(append_two, range(total_tasks)))

    ok = [response for response in responses if response.status_code == 200 and response.code == 0]
    failed = [response for response in responses if response not in ok]
    assert len(ok) == 15, [(r.status_code, r.code) for r in responses]
    assert len(failed) == total_tasks - 15
    assert all(response.status_code == 400 and response.code == 3005 for response in failed), [
        response.describe() for response in failed
    ]
    final = server.api().get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok()
    assert len(final) == 30
    assert [item["ordinal"] for item in final] == list(range(1, 31))
    assert len({item["id"] for item in final}) == 30
    _assert_disk_consistent(server, pid)

    # Mixed replace/append/delete concurrency: no 5xx, valid final manifest/disk state.
    mixed_barrier = threading.Barrier(12)
    allowed_errors = {(400, 3005), (400, 1000), (404, 3004)}

    def mutate(index: int):
        api = ApiClient(server.base_url)
        try:
            mixed_barrier.wait()
            if index % 3 == 0:
                return api.put(
                    f"/api/v1/problems/{pid}/testcases",
                    token=token,
                    json=[{"input": f"json-{index}", "output": "ok"}],
                )
            if index % 3 == 1:
                return _upload(
                    server,
                    token,
                    "POST",
                    pid,
                    [{"input": f"add-{index}", "output": "ok"}],
                )
            summaries = api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok()
            if not summaries:
                return api.get(f"/api/v1/problems/{pid}/testcases", token=token)
            target = summaries[len(summaries) // 2]["id"]
            return api.delete(
                f"/api/v1/problems/{pid}/testcases/{target}", token=token
            )
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=12) as pool:
        mixed = list(pool.map(mutate, range(12)))
    for response in mixed:
        assert response.status_code < 500, response.describe()
        if response.code != 0:
            assert (response.status_code, response.code) in allowed_errors, response.describe()
    # The list/detail endpoint and disk manifest must stay consistent.
    summaries = server.api().get(
        f"/api/v1/problems/{pid}/testcases", token=token
    ).assert_ok()
    assert len(summaries) <= 30
    for item in summaries:
        server.api().get(
            f"/api/v1/problems/{pid}/testcases/{item['id']}", token=token
        ).assert_ok()
    _assert_disk_consistent(server, pid)


@pytest.mark.stress
def test_archive_failed_uploads_and_problem_delete_races(archive_stress_server):
    server = archive_stress_server
    author, problem = _fresh_problem(server, "Archive Stress Fail ")
    pid = problem["id"]
    token = author["token"]
    seeded = _upload(server, token, "PUT", pid, [{"input": "seed", "output": "seed"}]).assert_ok()
    assert len(seeded) == 1
    bundles_before = _manifest_bundles(server, pid)

    invalid_payloads = [
        b"not-a-zip",
        make_testcases_archive([{"input": "ok"}]),
        make_testcases_archive(
            [{"input": "x" * 2049, "output": "y"}]
        ),
        make_testcases_archive([{"input": str(i), "output": str(i)} for i in range(31)]),
        make_testcases_archive([], raw_json=" " * (128 * 1024 + 1) + "[]"),
    ]
    barrier = threading.Barrier(CONCURRENCY)

    def invalid_upload(index: int):
        barrier.wait()
        method = "PUT" if index % 2 == 0 else "POST"
        return upload_archive(server, token, method, pid, invalid_payloads[index % len(invalid_payloads)])

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        responses = list(pool.map(invalid_upload, range(CONCURRENCY)))
    assert all(response.status_code == 400 for response in responses), [
        response.describe() for response in responses if response.status_code != 400
    ]
    assert {response.code for response in responses} <= {1000, 1001, 3005}
    summaries = server.api().get(
        f"/api/v1/problems/{pid}/testcases", token=token
    ).assert_ok()
    assert len(summaries) == 1
    assert _manifest_bundles(server, pid) == bundles_before
    _assert_disk_consistent(server, pid)

    # Concurrent upload + problem deletion must not leave files or return 5xx.
    for round_index in range(3):
        author_r, problem_r = _fresh_problem(server, f"Archive Delete Race {round_index} ")
        race_pid = problem_r["id"]
        race_token = author_r["token"]
        payload = make_testcases_archive(
            [{"input": f"case-{i}-" + "x" * 512, "output": "ok"} for i in range(15)]
        )

        def upload_race():
            return upload_archive(server, race_token, "PUT", race_pid, payload)

        def delete_race():
            return server.api().delete(f"/api/v1/problems/{race_pid}", token=race_token)

        with ThreadPoolExecutor(max_workers=2) as pool:
            upload_future = pool.submit(upload_race)
            # Slightly stagger so the upload has likely passed authentication and started parsing.
            delete_future = pool.submit(delete_race)
            upload_response = upload_future.result()
            delete_response = delete_future.result()
        assert upload_response.status_code < 500, upload_response.describe()
        assert delete_response.status_code < 500, delete_response.describe()
        assert delete_response.code in {0, 3001}, delete_response.describe()
        problem_dir = server.run_dir / "testcases" / str(race_pid)
        wait_until(lambda: not problem_dir.exists(), timeout=5.0)
        assert not problem_dir.exists()
        staging = server.run_dir / "testcases" / ".staging"
        wait_until(
            lambda: not staging.exists() or list(staging.iterdir()) == [], timeout=5.0
        )
        assert not staging.exists() or list(staging.iterdir()) == []
