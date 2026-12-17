from __future__ import annotations

import hashlib
import zipfile

import pytest

from support import settings
from support.agent import Agent, AgentOptions
from support.factories import (
    create_problem_with_case,
    register_user,
    replace_testcases,
    set_problem_status,
    submit,
    submit_problem,
    unique,
    wait_submission,
)
from support.server import ServerOptions


def _cache_paths(agent, problem_id: int, testcase_id: int):
    base = agent.cache_dir / str(problem_id)
    return base / f"{testcase_id}.zip", base / f"{testcase_id}.sha256"


@pytest.mark.e2e
@pytest.mark.isolate
def test_agent_caches_testcase_and_recovers_corrupt_file(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("cache"))
    problem = create_problem_with_case(
        e2e_server,
        author["token"],
        title=unique("Cache "),
        input_text="1 2\n",
        output_text="3\n",
    )
    testcases = e2e_server.api().get(
        f"/api/v1/problems/{problem['id']}/testcases", token=author["token"]
    ).assert_ok()
    testcase_id = testcases[0]["id"]

    code = "a,b=map(int,input().split());print(a+b)\n"
    first = submit(
        e2e_server, author["token"], problem["id"], language="PYTHON3", code=code
    )
    detail = wait_submission(e2e_server, first["id"], author["token"], timeout=120)
    assert detail["status"] == "ACCEPTED", detail

    zip_path, sha_path = _cache_paths(judge_agent, problem["id"], testcase_id)
    assert zip_path.is_file()
    assert sha_path.is_file()
    with zipfile.ZipFile(zip_path) as archive:
        assert any(name.endswith(".in") for name in archive.namelist())
    original_hash = sha_path.read_text().strip()
    assert len(original_hash) == 64

    # Corrupt the cached archive; the next claim must not trust it and should download again.
    zip_path.write_bytes(b"not a zip")
    second = submit(
        e2e_server, author["token"], problem["id"], language="PYTHON3", code=code
    )
    detail = wait_submission(e2e_server, second["id"], author["token"], timeout=120)
    assert detail["status"] == "ACCEPTED", detail
    with zipfile.ZipFile(zip_path) as archive:
        assert any(name.endswith(".in") for name in archive.namelist())
    assert sha_path.read_text().strip() == original_hash


@pytest.mark.e2e
@pytest.mark.isolate
def test_cache_is_refreshed_when_testcase_content_changes(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("cachechange"))
    problem = create_problem_with_case(
        e2e_server,
        author["token"],
        title=unique("Cache Change "),
        input_text="1 2\n",
        output_text="3\n",
    )
    code = "a,b=map(int,input().split());print(a+b)\n"
    first = submit(
        e2e_server, author["token"], problem["id"], language="PYTHON3", code=code
    )
    assert wait_submission(e2e_server, first["id"], author["token"])["status"] == "ACCEPTED"

    old_testcases = e2e_server.api().get(
        f"/api/v1/problems/{problem['id']}/testcases", token=author["token"]
    ).assert_ok()
    old_zip, old_sha = _cache_paths(judge_agent, problem["id"], old_testcases[0]["id"])
    old_hash = old_sha.read_text().strip()

    set_problem_status(e2e_server, author["token"], problem["id"], "DRAFT")
    new_cases = replace_testcases(
        e2e_server,
        author["token"],
        problem["id"],
        [{"input": "10 20\n", "output": "30\n"}],
    )
    submit_problem(e2e_server, author["token"], problem["id"])
    new_testcase_id = new_cases[0]["id"]
    second = submit(
        e2e_server, author["token"], problem["id"], language="PYTHON3", code=code
    )
    detail = wait_submission(e2e_server, second["id"], author["token"], timeout=120)
    assert detail["status"] == "ACCEPTED", detail

    new_zip, new_sha = _cache_paths(judge_agent, problem["id"], new_testcase_id)
    assert new_zip.is_file()
    assert new_sha.is_file()
    assert new_sha.read_text().strip() != old_hash


@pytest.mark.e2e
@pytest.mark.isolate
def test_cache_can_be_disabled(server_factory, run_dir):
    server = server_factory.start(
        ServerOptions(name="cache-disabled", db_name=settings.test_db_name("cache_disabled"))
    )
    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(
            name="cache-disabled-agent",
            node_id="cache-disabled-node",
            extra_yaml={
                "ioj": {
                    "agent": {
                        "testcase-cache": {
                            "enabled": False,
                        }
                    }
                }
            },
        ),
    )
    agent.start()
    try:
        author = register_user(server, username=unique("cachedisabled"))
        problem = create_problem_with_case(
            server,
            author["token"],
            title=unique("Cache Disabled "),
            input_text="1 1\n",
            output_text="2\n",
        )
        submission = submit(
            server,
            author["token"],
            problem["id"],
            language="PYTHON3",
            code="a,b=map(int,input().split());print(a+b)\n",
        )
        detail = wait_submission(server, submission["id"], author["token"], timeout=120)
        assert detail["status"] == "ACCEPTED", detail
        assert not list(agent.cache_dir.rglob("*.zip"))
        assert not list(agent.cache_dir.rglob("*.sha256"))
    finally:
        agent.stop()


@pytest.mark.e2e
@pytest.mark.isolate
def test_cache_hash_matches_downloaded_archive(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("cachehash"))
    problem = create_problem_with_case(
        e2e_server,
        author["token"],
        title=unique("Cache Hash "),
        input_text="2 3\n",
        output_text="5\n",
    )
    testcase = e2e_server.api().get(
        f"/api/v1/problems/{problem['id']}/testcases", token=author["token"]
    ).assert_ok()[0]
    submission = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="PYTHON3",
        code="a,b=map(int,input().split());print(a+b)\n",
    )
    assert wait_submission(
        e2e_server, submission["id"], author["token"]
    )["status"] == "ACCEPTED"
    zip_path, sha_path = _cache_paths(judge_agent, problem["id"], testcase["id"])
    digest = hashlib.sha256(zip_path.read_bytes()).hexdigest()
    assert sha_path.read_text().strip() == digest
