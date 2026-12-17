from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor

import pytest

from support.factories import create_problem, register_user, replace_testcases, unique
from support.http import ApiClient


@pytest.mark.api
def test_testcase_crud_and_permissions(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("tc"))
    other = register_user(default_server, username=unique("tcother"))
    problem = create_problem(default_server, author["token"], title=unique("Testcase "))
    problem_id = problem["id"]
    token = author["token"]

    created = api.post(
        f"/api/v1/problems/{problem_id}/testcases",
        token=token,
        json={"input": "1 2\n", "output": "3\n"},
    ).assert_ok()
    assert created["ordinal"] == 1
    assert created["inputBytes"] == 4
    assert created["outputBytes"] == 2
    testcase_id = created["id"]

    second = api.post(
        f"/api/v1/problems/{problem_id}/testcases",
        token=token,
        json={"input": "4 5\n", "output": "9\n"},
    ).assert_ok()
    assert second["ordinal"] == 2

    listed = api.get(f"/api/v1/problems/{problem_id}/testcases", token=token).assert_ok()
    assert [item["ordinal"] for item in listed] == [1, 2]
    assert all("input" not in item for item in listed)

    detail = api.get(
        f"/api/v1/problems/{problem_id}/testcases/{testcase_id}", token=token
    ).assert_ok()
    assert detail["input"] == "1 2\n"
    assert detail["output"] == "3\n"

    replaced = replace_testcases(
        default_server,
        token,
        problem_id,
        [{"input": "a\n", "output": "b\n"}, {"input": "c\n", "output": "d\n"}],
    )
    assert [item["ordinal"] for item in replaced] == [1, 2]
    assert api.get(
        f"/api/v1/problems/{problem_id}/testcases/{testcase_id}", token=token
    ).assert_error(3004, status=404)

    api.delete(
        f"/api/v1/problems/{problem_id}/testcases/{replaced[0]['id']}", token=token
    ).assert_ok()
    remaining = api.get(f"/api/v1/problems/{problem_id}/testcases", token=token).assert_ok()
    assert len(remaining) == 1

    api.get(f"/api/v1/problems/{problem_id}/testcases").assert_error(1002, status=401)
    api.get(
        f"/api/v1/problems/{problem_id}/testcases", token=other["token"]
    ).assert_error(1003, status=403)
    api.delete(
        f"/api/v1/problems/{problem_id}/testcases/{remaining[0]['id']}",
        token=other["token"],
    ).assert_error(1003, status=403)

    api.get(
        f"/api/v1/problems/{problem_id}/testcases/999999", token=token
    ).assert_error(3004, status=404)


@pytest.mark.api
def test_replacing_with_empty_list_clears_testcases(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("tcclear"))
    problem = create_problem(default_server, author["token"], title=unique("Clear "))
    replace_testcases(
        default_server,
        author["token"],
        problem["id"],
        [{"input": "1\n", "output": "2\n"}],
    )
    assert api.put(
        f"/api/v1/problems/{problem['id']}/testcases", token=author["token"], json=[]
    ).assert_ok() == []
    assert api.get(
        f"/api/v1/problems/{problem['id']}/testcases", token=author["token"]
    ).assert_ok() == []


@pytest.mark.api
def test_testcase_files_and_concurrent_adds(default_server):
    author = register_user(default_server, username=unique("tcfiles"))
    problem = create_problem(default_server, author["token"], title=unique("Files "))
    problem_id = problem["id"]
    problem_dir = default_server.run_dir / "testcases" / str(problem_id)
    assert not problem_dir.exists()

    def add(index: int):
        api = ApiClient(default_server.base_url)
        try:
            return api.post(
                f"/api/v1/problems/{problem_id}/testcases",
                token=author["token"],
                json={"input": f"{index}\n", "output": f"{index}\n"},
            )
        finally:
            api.close()

    with ThreadPoolExecutor(max_workers=10) as pool:
        responses = list(pool.map(add, range(10)))
    assert all(response.status_code == 200 for response in responses)
    ordinals = sorted(response.data["ordinal"] for response in responses)
    assert ordinals == list(range(1, 11))

    assert (problem_dir / "manifest.json").is_file()
    assert len(list(problem_dir.glob("*.zip"))) == 10

    default_server.api().delete(
        f"/api/v1/problems/{problem_id}", token=author["token"]
    ).assert_ok()
    assert not problem_dir.exists()


@pytest.mark.api
def test_checker_read_write_clear_and_permissions(default_server):
    api = default_server.api()
    author = register_user(default_server, username=unique("checker"))
    other = register_user(default_server, username=unique("checkerother"))
    problem = create_problem(default_server, author["token"], title=unique("Checker "))
    problem_id = problem["id"]
    token = author["token"]

    source = "#include <bits/stdc++.h>\nint main(){return 0;}\n"
    api.put(f"/api/v1/problems/{problem_id}/checker", token=token, json={"code": source}).assert_ok()
    assert api.get(f"/api/v1/problems/{problem_id}/checker", token=token).assert_ok()["code"] == source
    assert api.get(f"/api/v1/problems/{problem_id}", token=token).assert_ok()["hasChecker"] is True

    api.get(f"/api/v1/problems/{problem_id}/checker").assert_error(1002, status=401)
    api.get(f"/api/v1/problems/{problem_id}/checker", token=other["token"]).assert_error(
        1003, status=403
    )
    api.put(
        f"/api/v1/problems/{problem_id}/checker",
        token=other["token"],
        json={"code": source},
    ).assert_error(1003, status=403)

    api.put(f"/api/v1/problems/{problem_id}/checker", token=token, json={"code": ""}).assert_ok()
    assert api.get(f"/api/v1/problems/{problem_id}/checker", token=token).assert_ok()["code"] == ""
    assert api.get(f"/api/v1/problems/{problem_id}", token=token).assert_ok()["hasChecker"] is False
