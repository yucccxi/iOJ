from __future__ import annotations

import pytest

from support.factories import create_problem, register_user, replace_testcases, unique
from support.testcase_archive import make_testcases_archive, upload_archive

JS_MAX_SAFE_INTEGER = 2**53 - 1


def _as_decimal_id(value: object) -> int:
    assert isinstance(value, str), f"testcase id must be a JSON string, got {value!r}"
    assert value.isascii() and value.isdigit(), f"testcase id is not decimal: {value!r}"
    parsed = int(value)
    assert parsed > 0
    assert str(parsed) == value, f"testcase id has non-canonical formatting: {value!r}"
    return parsed


def _assert_string_ids(items: list[dict], *, expected: int) -> None:
    assert len(items) == expected
    for item in items:
        _as_decimal_id(item["id"])


@pytest.mark.api
def test_json_endpoints_return_string_testcase_ids_and_roundtrip(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("tcstr"))
    token = author["token"]
    pid = create_problem(default_server, token, title=unique("TestcaseId "))["id"]

    created = api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json={"input": "1 2\n", "output": "3\n"},
    ).assert_ok()
    created_id = created["id"]
    _as_decimal_id(created_id)

    second = api.post(
        f"/api/v1/problems/{pid}/testcases",
        token=token,
        json={"input": "4 5\n", "output": "9\n"},
    ).assert_ok()
    second_id = second["id"]
    _as_decimal_id(second_id)
    assert second_id != created_id

    listed = api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok()
    _assert_string_ids(listed, expected=2)
    assert [item["id"] for item in listed] == [created_id, second_id]

    detail = api.get(
        f"/api/v1/problems/{pid}/testcases/{created_id}", token=token
    ).assert_ok()
    assert detail["id"] == created_id
    assert detail["input"] == "1 2\n"
    assert detail["output"] == "3\n"

    replaced = replace_testcases(
        default_server,
        token,
        pid,
        [{"input": "a\n", "output": "b\n"}, {"input": "c\n", "output": "d\n"}],
    )
    _assert_string_ids(replaced, expected=2)
    assert {item["id"] for item in replaced}.isdisjoint({created_id, second_id})
    for old_id in (created_id, second_id):
        api.get(
            f"/api/v1/problems/{pid}/testcases/{old_id}", token=token
        ).assert_error(3004, status=404)

    new_id = replaced[0]["id"]
    api.delete(f"/api/v1/problems/{pid}/testcases/{new_id}", token=token).assert_ok()
    remaining = api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok()
    _assert_string_ids(remaining, expected=1)
    assert remaining[0]["id"] == replaced[1]["id"]

    cleared = api.put(
        f"/api/v1/problems/{pid}/testcases", token=token, json=[]
    ).assert_ok()
    assert cleared == []


@pytest.mark.api
def test_archive_endpoints_return_string_testcase_ids(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("tcstrarch"))
    token = author["token"]
    pid = create_problem(default_server, token, title=unique("ArchiveId "))["id"]

    appended = upload_archive(
        default_server,
        token,
        "POST",
        pid,
        make_testcases_archive([{"input": "a\n", "output": "b\n"}]),
    ).assert_ok()
    _assert_string_ids(appended, expected=1)
    first_id = appended[0]["id"]

    appended_again = upload_archive(
        default_server,
        token,
        "POST",
        pid,
        make_testcases_archive(
            [{"input": "c\n", "output": "d\n"}, {"input": "e\n", "output": "f\n"}]
        ),
    ).assert_ok()
    _assert_string_ids(appended_again, expected=3)
    assert appended_again[0]["id"] == first_id
    assert len({item["id"] for item in appended_again}) == 3

    replaced = upload_archive(
        default_server,
        token,
        "PUT",
        pid,
        make_testcases_archive([{"input": "g\n", "output": "h\n"}]),
    ).assert_ok()
    _assert_string_ids(replaced, expected=1)
    assert replaced[0]["id"] != first_id
    api.get(
        f"/api/v1/problems/{pid}/testcases/{first_id}", token=token
    ).assert_error(3004, status=404)


@pytest.mark.api
def test_large_testcase_id_beyond_js_safe_integer_roundtrips(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("tcbig"))
    token = author["token"]
    pid = create_problem(default_server, token, title=unique("LargeId "))["id"]

    large_id: str | None = None
    large_input = ""
    for index in range(25):
        input_text = f"large-{index}\n"
        created = api.post(
            f"/api/v1/problems/{pid}/testcases",
            token=token,
            json={"input": input_text, "output": f"out-{index}\n"},
        ).assert_ok()
        value = _as_decimal_id(created["id"])
        if value > JS_MAX_SAFE_INTEGER:
            large_id = created["id"]
            large_input = input_text
            break
        # A 63-bit random id falls inside the JS safe range with probability 1/1024.
    assert large_id is not None, "expected at least one id above JS_MAX_SAFE_INTEGER"
    assert int(large_id) > JS_MAX_SAFE_INTEGER

    detail = api.get(
        f"/api/v1/problems/{pid}/testcases/{large_id}", token=token
    ).assert_ok()
    assert detail["id"] == large_id
    assert detail["input"] == large_input

    listed = api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_ok()
    assert large_id in [item["id"] for item in listed]

    # Appending via ZIP archive must preserve the large id losslessly in the snapshot.
    appended = upload_archive(
        default_server,
        token,
        "POST",
        pid,
        make_testcases_archive([{"input": "zip\n", "output": "archive\n"}]),
    ).assert_ok()
    assert large_id in [item["id"] for item in appended]

    # Deleting with the exact string works; the id no longer exists afterwards.
    api.delete(
        f"/api/v1/problems/{pid}/testcases/{large_id}", token=token
    ).assert_ok()
    api.get(
        f"/api/v1/problems/{pid}/testcases/{large_id}", token=token
    ).assert_error(3004, status=404)


@pytest.mark.api
def test_invalid_testcase_id_path_returns_bad_request(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("tcbadid"))
    token = author["token"]
    pid = create_problem(default_server, token, title=unique("BadTid "))["id"]

    for invalid in ("abc", "12x", "99999999999999999999"):
        api.get(
            f"/api/v1/problems/{pid}/testcases/{invalid}", token=token
        ).assert_error(1000, status=400)
        api.delete(
            f"/api/v1/problems/{pid}/testcases/{invalid}", token=token
        ).assert_error(1000, status=400)

    for missing in ("999999999999", "-1"):
        api.get(
            f"/api/v1/problems/{pid}/testcases/{missing}", token=token
        ).assert_error(3004, status=404)
        api.delete(
            f"/api/v1/problems/{pid}/testcases/{missing}", token=token
        ).assert_error(3004, status=404)
