from __future__ import annotations

import codecs
import json
import warnings
import zipfile

import pytest

from support import settings
from support.factories import create_problem, register_user, unique
from support.http import ApiClient
from support.server import ServerOptions
from support.testcase_archive import (
    archive_path,
    build_archive,
    make_testcases_archive,
    upload_archive,
)

MAX_TESTCASE_BYTES = 64
MAX_TESTCASES = 3
MAX_ARCHIVE_BYTES = 2048
MAX_JSON_BYTES = 1024


@pytest.fixture(scope="session")
def archive_server(server_factory):
    return server_factory.start(
        ServerOptions(
            name="archive-limits",
            db_name=settings.test_db_name("archive_limits"),
            max_testcase_bytes=MAX_TESTCASE_BYTES,
            max_testcases=MAX_TESTCASES,
            max_testcase_archive_bytes=MAX_ARCHIVE_BYTES,
            max_testcase_json_bytes=MAX_JSON_BYTES,
            max_testcase_import_concurrency=4,
        )
    )


def _new_problem(server, prefix: str = "Archive "):
    author = register_user(server, username=unique("arc"))
    problem = create_problem(server, author["token"], title=unique(prefix))
    return author, problem


def _seed_cases(server, token: str, problem_id: int, cases: list[dict[str, str]]) -> list[dict]:
    return server.api().put(
        f"/api/v1/problems/{problem_id}/testcases",
        token=token,
        json=cases,
    ).assert_ok()


def _snapshot(server, token: str, problem_id: int) -> dict:
    api = server.api()
    summaries = api.get(f"/api/v1/problems/{problem_id}/testcases", token=token).assert_ok()
    details = {
        item["id"]: api.get(
            f"/api/v1/problems/{problem_id}/testcases/{item['id']}", token=token
        ).assert_ok()
        for item in summaries
    }
    problem_dir = server.run_dir / "testcases" / str(problem_id)
    bundles = sorted(path.name for path in problem_dir.glob("*.zip")) if problem_dir.exists() else []
    return {"summaries": summaries, "details": details, "bundles": bundles}


def _assert_clean_staging(server) -> None:
    staging = server.run_dir / "testcases" / ".staging"
    assert not staging.exists() or list(staging.iterdir()) == []


@pytest.mark.api
def test_archive_replace_append_detail_and_utf8(archive_server):
    server = archive_server
    api = server.api()
    author, problem = _new_problem(server, "Archive Replace ")
    pid = problem["id"]
    token = author["token"]

    payload = make_testcases_archive(
        [
            {"input": "1 2\n", "output": "3\n"},
            {"input": "你", "output": "", "ignored": {"nested": [1, 2, 3]}},
            {"input": "", "output": "line1\nline2\t\"quoted\""},
        ]
    )
    replaced = upload_archive(server, token, "PUT", pid, payload).assert_ok()
    assert [item["ordinal"] for item in replaced] == [1, 2, 3]
    assert replaced[0]["inputBytes"] == 4
    assert replaced[0]["outputBytes"] == 2
    assert replaced[1]["inputBytes"] == 3
    assert replaced[1]["outputBytes"] == 0
    assert replaced[2]["inputBytes"] == 0
    assert replaced[2]["outputBytes"] == len('line1\nline2\t"quoted"'.encode())
    old_ids = {item["id"] for item in replaced}

    details = {
        item["ordinal"]: api.get(
            f"/api/v1/problems/{pid}/testcases/{item['id']}", token=token
        ).assert_ok()
        for item in replaced
    }
    assert details[1]["input"] == "1 2\n"
    assert details[1]["output"] == "3\n"
    assert details[2]["input"] == "你"
    assert details[2]["output"] == ""
    assert details[2]["ordinal"] == 2
    assert details[3]["input"] == ""
    assert details[3]["output"] == 'line1\nline2\t"quoted"'

    # Replace clears old data and assigns new ids.
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)
        payload_two = build_archive(
            [
                (
                    "testcases.json",
                    '[{"output":"out-first","input":"in-second"}]',
                )
            ]
        )
    single = upload_archive(server, token, "PUT", pid, payload_two).assert_ok()
    assert len(single) == 1
    assert single[0]["ordinal"] == 1
    assert single[0]["id"] not in old_ids
    detail = api.get(
        f"/api/v1/problems/{pid}/testcases/{single[0]['id']}", token=token
    ).assert_ok()
    assert detail["input"] == "in-second"
    assert detail["output"] == "out-first"
    for old_id in old_ids:
        api.get(f"/api/v1/problems/{pid}/testcases/{old_id}", token=token).assert_error(
            3004, status=404
        )

    # Append preserves existing ids and continues ordinals after the current maximum.
    appended = upload_archive(
        server,
        token,
        "POST",
        pid,
        make_testcases_archive(
            [{"input": "b", "output": "c"}, {"input": "d", "output": "e"}]
        ),
    ).assert_ok()
    assert [item["ordinal"] for item in appended] == [1, 2, 3]
    assert appended[0]["id"] == single[0]["id"]
    assert appended[0]["inputBytes"] == len(b"in-second")
    assert len({item["id"] for item in appended}) == 3

    # Deleting the middle one keeps gaps; the next append uses max ordinal + 1.
    middle = appended[1]
    api.delete(f"/api/v1/problems/{pid}/testcases/{middle['id']}", token=token).assert_ok()
    after_delete = api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok()
    assert [item["ordinal"] for item in after_delete] == [1, 3]

    # Empty array append is a successful no-op returning the current list.
    noop = upload_archive(
        server, token, "POST", pid, make_testcases_archive([])
    ).assert_ok()
    assert noop == after_delete

    appended_after_gap = upload_archive(
        server,
        token,
        "POST",
        pid,
        make_testcases_archive([{"input": "gap", "output": "filled"}]),
    ).assert_ok()
    assert [item["ordinal"] for item in appended_after_gap] == [1, 3, 4]
    assert appended_after_gap[-1]["inputBytes"] == 3
    assert appended_after_gap[-1]["outputBytes"] == 6

    # Empty array replace clears all test cases.
    cleared = upload_archive(
        server, token, "PUT", pid, make_testcases_archive([])
    ).assert_ok()
    assert cleared == []
    assert api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok() == []
    _assert_clean_staging(server)


@pytest.mark.api
def test_archive_permissions_http_and_json_endpoints_unchanged(archive_server):
    server = archive_server
    api = server.api()
    author, problem = _new_problem(server, "Archive Auth ")
    other = register_user(server, username=unique("arcother"))
    admin_token = server.login_admin()
    pid = problem["id"]
    token = author["token"]
    payload = make_testcases_archive([{"input": "1", "output": "2"}])

    upload_archive(server, None, "POST", pid, payload).assert_error(1002, status=401)
    upload_archive(server, None, "PUT", pid, payload).assert_error(1002, status=401)
    upload_archive(server, other["token"], "POST", pid, payload).assert_error(1003, status=403)
    upload_archive(server, other["token"], "PUT", pid, payload).assert_error(1003, status=403)

    upload_archive(server, token, "POST", 999_999_999, payload).assert_error(3001, status=404)

    # Administrator is allowed even when not the author.
    admin_result = upload_archive(server, admin_token, "PUT", pid, payload).assert_ok()
    assert len(admin_result) == 1

    # JSON endpoints on /testcases still work as before.
    created = api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json={"input": "json-in", "output": "json-out"},
    ).assert_ok()
    assert created["ordinal"] == 2
    json_replaced = api.put(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json=[{"input": "only", "output": "one"}],
    ).assert_ok()
    assert [item["ordinal"] for item in json_replaced] == [1]

    # /archive requires multipart/form-data; JSON gets 415 without breaking the JSON route.
    api.post(
        archive_path(pid),
        token=token,
        json=[{"input": "x", "output": "y"}],
    ).assert_error(1000, status=415)
    api.put(
        archive_path(pid),
        token=token,
        json=[{"input": "x", "output": "y"}],
    ).assert_error(1000, status=415)

    # Missing file part and empty file part are rejected with 400 + 1000.
    api.request(
        "POST",
        archive_path(pid),
        token=token,
        files={"other": ("other.bin", b"x", "application/octet-stream")},
    ).assert_error(1000, status=400)
    api.request(
        "POST",
        archive_path(pid),
        token=token,
        files={"file": ("testcases.zip", b"", "application/zip")},
    ).assert_error(1000, status=400)

    # Methods without a mapping still return 405.
    api.patch(archive_path(pid), token=token).assert_error(1000, status=405)
    _assert_clean_staging(server)


@pytest.mark.api
def test_archive_zip_structure_errors_are_atomic(archive_server):
    server = archive_server
    author, problem = _new_problem(server, "Archive Zip ")
    pid = problem["id"]
    token = author["token"]
    _seed_cases(
        server,
        token,
        pid,
        [{"input": "keep\n", "output": "old\n"}, {"input": "two", "output": "2"}],
    )
    baseline = _snapshot(server, token, pid)
    valid = make_testcases_archive([{"input": "a", "output": "b"}])

    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)
        bad_zips = [
            b"not a zip at all",
            build_archive([]),
            build_archive([("other.json", "[]")]),
            build_archive([("dir/testcases.json", "[]")]),
            build_archive([("testcases.json", "[]"), ("extra.txt", "hello")]),
            build_archive([("extra.txt", "hello"), ("testcases.json", "[]")]),
            build_archive([("testcases.json", "[]"), ("folder/", "")]),
            build_archive([("testcases.json", "[]"), ("testcases.json", "[]")]),
            valid[: len(valid) // 2],
        ]
    for payload in bad_zips:
        upload_archive(server, token, "PUT", pid, payload).assert_error(1000, status=400)
        assert _snapshot(server, token, pid) == baseline
        _assert_clean_staging(server)

    # CRC mismatch in a stored ZIP entry.
    crc_zip = build_archive(
        [("testcases.json", '[{"input":"hello","output":"ok"}]')],
        compression=zipfile.ZIP_STORED,
    )
    corrupted = crc_zip.replace(b'"hello"', b'"hellp"')
    assert corrupted != crc_zip
    upload_archive(server, token, "PUT", pid, corrupted).assert_error(1000, status=400)
    assert _snapshot(server, token, pid) == baseline

    # Encrypted flag set in local and central headers.
    encrypted = bytearray(
        build_archive(
            [("testcases.json", '[{"input":"x","output":"y"}]')],
            compression=zipfile.ZIP_STORED,
        )
    )
    encrypted[6] |= 1
    encrypted[7] |= 1
    central = encrypted.find(b"PK\x01\x02")
    assert central != -1
    encrypted[central + 8] |= 1
    encrypted[central + 9] |= 1
    upload_archive(server, token, "PUT", pid, bytes(encrypted)).assert_error(
        1000, status=400
    )
    assert _snapshot(server, token, pid) == baseline
    _assert_clean_staging(server)


@pytest.mark.api
def test_archive_json_schema_and_syntax_errors_are_atomic(archive_server):
    server = archive_server
    author, problem = _new_problem(server, "Archive Json ")
    pid = problem["id"]
    token = author["token"]
    _seed_cases(server, token, pid, [{"input": "keep", "output": "stay"}])
    baseline = _snapshot(server, token, pid)

    bad_1000 = [
        b"",
        b"{",
        b"[] []",
        b'{"input":"a","output":"b"}',
        b'[{"input":"a","output":"b"},]',
        b'/*comment*/ [{"input":"a","output":"b"}]',
        b'[{"input":"a","output":"b"}] trailing',
        b'[{"input":"a/"',
        b'[1]',
        b'[{"input":1,"output":"b"}]',
        b'[{"input":"a","output":false}]',
        b'[{"input":"\xff","output":"b"}]',
        b'[{"input":"a","output":"b"}]' * 2,
    ]
    # The last item above has two adjacent JSON arrays without comma/space: invalid JSON too.
    utf16 = json.dumps([{"input": "a", "output": "b"}]).encode("utf-16")
    bad_1000.append(utf16)

    for raw in bad_1000:
        payload = build_archive([("testcases.json", raw)])
        upload_archive(server, token, "PUT", pid, payload).assert_error(1000, status=400)
        assert _snapshot(server, token, pid) == baseline
        _assert_clean_staging(server)

    bad_1001 = [
        b'[{"output":"b"}]',
        b'[{"input":"a"}]',
        b'[{"input":null,"output":"b"}]',
        b'[{"input":"a","output":null}]',
        b'[{"input":"a","input":"b","output":"c"}]',
        b'[{"input":"a","output":"b","output":"c"}]',
        b'[{"input":"a","output":"b"},{"input":"c"}]',
    ]
    for raw in bad_1001:
        payload = build_archive([("testcases.json", raw)])
        upload_archive(server, token, "POST", pid, payload).assert_error(1001, status=400)
        assert _snapshot(server, token, pid) == baseline
        _assert_clean_staging(server)

    # UTF-8 BOM and unknown fields are accepted.
    bom_payload = build_archive(
        [
            (
                "testcases.json",
                codecs.BOM_UTF8
                + b'[{"unknown":{"deep":[1,2,{"x":true}]},"input":"a","output":"b"}]',
            )
        ]
    )
    uploaded = upload_archive(server, token, "PUT", pid, bom_payload).assert_ok()
    assert len(uploaded) == 1
    detail = server.api().get(
        f"/api/v1/problems/{pid}/testcases/{uploaded[0]['id']}", token=token
    ).assert_ok()
    assert detail["input"] == "a"
    assert detail["output"] == "b"


@pytest.mark.api
def test_archive_size_count_and_zip_bomb_limits(archive_server):
    server = archive_server
    author, problem = _new_problem(server, "Archive Limits ")
    pid = problem["id"]
    token = author["token"]
    api = server.api()

    def upload(cases=None, *, raw=None, method="PUT"):
        payload = make_testcases_archive(cases or [], raw_json=raw)
        return upload_archive(server, token, method, pid, payload)

    # Exact byte boundaries for input and output (UTF-8 bytes, not characters).
    exact = "a" * MAX_TESTCASE_BYTES
    ok = upload([{"input": exact, "output": exact}]).assert_ok()
    assert ok[0]["inputBytes"] == MAX_TESTCASE_BYTES
    assert ok[0]["outputBytes"] == MAX_TESTCASE_BYTES

    upload([{"input": exact + "a", "output": "ok"}]).assert_error(1000, status=400)
    upload([{"input": "ok", "output": exact + "a"}]).assert_error(1000, status=400)

    multibyte_exact = "你" * 21 + "a"  # 63 + 1 = 64 UTF-8 bytes, 22 characters
    ok = upload([{"input": multibyte_exact, "output": "ok"}]).assert_ok()
    assert ok[0]["inputBytes"] == MAX_TESTCASE_BYTES
    upload([{"input": "你" * 22, "output": "ok"}]).assert_error(1000, status=400)
    upload([{"input": "ok", "output": "你" * 22}]).assert_error(1000, status=400)

    # Escaped sequence: decoded byte count is what matters.
    escaped_ok = r'[{"input":"' + "\\u4f60" * 21 + r'","output":"ok"}]'
    escaped_ok_case = json.loads(escaped_ok)
    assert upload(raw=escaped_ok).assert_ok()[0]["inputBytes"] == 63
    assert escaped_ok_case[0]["input"] == "你" * 21
    escaped_bad = r'[{"input":"' + "\\u4f60" * 22 + r'","output":"ok"}]'
    upload(raw=escaped_bad).assert_error(1000, status=400)

    # Test case count limit: exactly 3 allowed, 4 rejected.
    three = [{"input": str(i), "output": str(i)} for i in range(3)]
    replaced = upload(three).assert_ok()
    assert len(replaced) == 3
    over_count = upload(three + [{"input": "x", "output": "y"}], method="POST")
    over_count.assert_error(3005, status=400)
    assert len(api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok()) == 3

    # Append limit is checked against existing rows atomically.
    before_count_error = _snapshot(server, token, pid)
    upload([{"input": "a", "output": "b"}], method="POST").assert_error(3005, status=400)
    assert len(api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok()) == 3
    # Replace with 4 entries also fails 3005 without touching old rows.
    upload(three + [{"input": "x", "output": "y"}], method="PUT").assert_error(3005, status=400)
    assert _snapshot(server, token, pid) == before_count_error

    # JSON uncompressed size limit exact boundary.
    compact = json.dumps(
        [{"input": "x", "output": "y"}], ensure_ascii=False, separators=(",", ":")
    ).encode()
    padding = MAX_JSON_BYTES - len(compact)
    assert padding > 0
    exact_json = b" " * padding + compact
    assert len(exact_json) == MAX_JSON_BYTES
    assert upload(cases=None, raw=exact_json).assert_ok()
    too_big_json = b" " + exact_json
    assert len(too_big_json) == MAX_JSON_BYTES + 1
    upload(raw=too_big_json).assert_error(1000, status=400)

    # ZIP compressed size limit exact boundary using a ZIP comment (not counted as JSON).
    entries = [("testcases.json", compact)]
    base = build_archive(entries)
    assert len(base) < MAX_ARCHIVE_BYTES
    exact_zip = build_archive(
        entries, comment=b"c" * (MAX_ARCHIVE_BYTES - len(base))
    )
    assert len(exact_zip) == MAX_ARCHIVE_BYTES
    upload_archive(server, token, "PUT", pid, exact_zip).assert_ok()
    too_big_zip = build_archive(
        entries, comment=b"c" * (MAX_ARCHIVE_BYTES - len(base) + 1)
    )
    assert len(too_big_zip) == MAX_ARCHIVE_BYTES + 1
    upload_archive(server, token, "PUT", pid, too_big_zip).assert_error(1000, status=400)

    # A highly compressible JSON (zip bomb) is stopped by the decompressed limit.
    before = _snapshot(server, token, pid)
    bomb_raw = b" " * (MAX_JSON_BYTES * 20) + compact
    bomb_zip = build_archive([("testcases.json", bomb_raw)])
    assert len(bomb_zip) < MAX_ARCHIVE_BYTES
    upload_archive(server, token, "PUT", pid, bomb_zip).assert_error(1000, status=400)
    assert _snapshot(server, token, pid) == before
    _assert_clean_staging(server)


@pytest.mark.api
def test_archive_failure_mid_batch_keeps_old_data_and_cleans_files(archive_server):
    server = archive_server
    author, problem = _new_problem(server, "Archive Atomic ")
    pid = problem["id"]
    token = author["token"]
    _seed_cases(
        server,
        token,
        pid,
        [{"input": "one", "output": "1"}, {"input": "two", "output": "2"}],
    )
    baseline = _snapshot(server, token, pid)

    # Valid first item, invalid second item: replace/append must leave the old set untouched.
    failed_replace = make_testcases_archive(
        [{"input": "new", "output": "new"}, {"input": "missing-output"}]
    )
    upload_archive(server, token, "PUT", pid, failed_replace).assert_error(1001, status=400)
    assert _snapshot(server, token, pid) == baseline
    _assert_clean_staging(server)

    failed_append = make_testcases_archive(
        [{"input": "x" * (MAX_TESTCASE_BYTES + 1), "output": "y"}]
    )
    upload_archive(server, token, "POST", pid, failed_append).assert_error(1000, status=400)
    assert _snapshot(server, token, pid) == baseline
    _assert_clean_staging(server)

    # Deleting the problem removes its directory, and uploading to it returns 3001.
    api = server.api()
    api.delete(f"/api/v1/problems/{pid}", token=token).assert_ok()
    assert not (server.run_dir / "testcases" / str(pid)).exists()
    upload_archive(
        server, token, "PUT", pid, make_testcases_archive([{"input": "a", "output": "b"}])
    ).assert_error(3001, status=404)
    _assert_clean_staging(server)


@pytest.mark.api
def test_multipart_layer_limit_is_unified_error(server_factory):
    server = server_factory.start(
        ServerOptions(
            name="archive-multipart",
            db_name=settings.test_db_name("archive_multipart"),
            max_testcase_bytes=2048,
            max_testcases=10,
            max_testcase_archive_bytes=1024 * 1024,
            max_testcase_json_bytes=1024 * 1024,
            extra_yaml={
                "spring": {
                    "servlet": {
                        "multipart": {
                            "max-file-size": 100,
                            "max-request-size": 1024,
                        }
                    }
                }
            },
        )
    )
    author, problem = _new_problem(server, "Archive Multipart ")
    payload = make_testcases_archive(
        [{"input": "x" * 400, "output": "y" * 400}]
    )
    assert len(payload) > 100
    upload_archive(server, author["token"], "PUT", problem["id"], payload).assert_error(
        1000, status=400
    )
