from __future__ import annotations

import hashlib
import io
import zipfile

import pytest

from support.factories import create_problem_with_case, register_user, submit, unique
from support.proc import wait_until

ALL_LANGUAGES = ["JAVA", "CPP", "C", "PYTHON3"]


def _bootstrap(api, key: str):
    return api.get("/internal/judge/config", token=key).assert_ok()


def _heartbeat(api, key: str, node_id: str):
    return api.post(
        "/internal/judge/nodes/heartbeat",
        token=key,
        json={
            "nodeId": node_id,
            "hostname": "test-host",
            "version": "0.0.1",
            "languages": ALL_LANGUAGES,
            "maxConcurrency": 1,
            "runningTasks": 0,
            "isolateVersion": "test",
        },
    ).assert_ok()


def _claim(api, key: str, node_id: str, max_tasks: int = 1):
    return api.post(
        "/internal/judge/tasks/claim",
        token=key,
        json={
            "nodeId": node_id,
            "maxTasks": max_tasks,
            "languages": ALL_LANGUAGES,
            "protocolVersion": 5,
        },
    ).assert_ok()


def _submit_cpp(server, token: str, problem_id: int):
    return submit(
        server,
        token,
        problem_id,
        language="CPP",
        code="#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<'\\n';}\n",
    )


@pytest.mark.judge
def test_internal_protocol_claim_download_heartbeat_and_result(protocol_server):
    api = protocol_server.api()
    admin = protocol_server.login_admin()
    author = register_user(protocol_server, username=unique("protoauthor"))
    problem = create_problem_with_case(
        protocol_server, author["token"], title=unique("Protocol ")
    )
    submission = _submit_cpp(protocol_server, author["token"], problem["id"])

    created = api.post(
        "/api/v1/admin/judge-keys", token=admin, json={"name": unique("key-")}
    ).assert_ok()
    key = created["key"]
    assert key.startswith("jsk_")

    bootstrap = _bootstrap(api, key)
    assert bootstrap["protocolVersion"] == 5
    assert set(bootstrap["requiredLanguages"]) == set(ALL_LANGUAGES)
    assert set(bootstrap["languages"]) == set(ALL_LANGUAGES)
    assert bootstrap["checkerEnabled"] is True
    assert bootstrap["checkerProbeCommands"]

    node_id = unique("node-")
    heartbeat = _heartbeat(api, key, node_id)
    assert heartbeat["offlineSeconds"] > 0

    # Every configured language must be declared by the agent.
    api.post(
        "/internal/judge/tasks/claim",
        token=key,
        json={
            "nodeId": node_id,
            "maxTasks": 1,
            "languages": ["JAVA"],
            "protocolVersion": 5,
        },
    ).assert_error(1005, status=409)

    claimed = _claim(api, key, node_id)
    tasks = claimed["tasks"]
    assert len(tasks) == 1
    task = tasks[0]
    assert task["submissionId"] == submission["id"]
    assert task["problemId"] == problem["id"]
    assert task["claimToken"]
    assert task["leaseSeconds"] >= 30
    assert task["language"] == "CPP"
    assert task["timeLimitMs"] == 2000
    assert task["memoryLimitMb"] == 256
    assert len(task["testcaseRefs"]) == 1
    ref = task["testcaseRefs"][0]
    assert ref["ordinal"] == 1
    assert ref["size"] > 0
    assert len(ref["sha256"]) == 64

    zip_response = api.get(
        f"/internal/judge/tasks/{submission['id']}/testcases/{ref['id']}",
        token=key,
        params={"claimToken": task["claimToken"], "sha256": ref["sha256"]},
    )
    assert zip_response.status_code == 200
    assert "application/zip" in zip_response.headers.get("content-type", "")
    assert hashlib.sha256(zip_response.content).hexdigest() == ref["sha256"]
    with zipfile.ZipFile(io.BytesIO(zip_response.content)) as archive:
        names = archive.namelist()
        assert any(name.endswith(".in") for name in names)
        assert any(name.endswith(".out") for name in names)
        input_text = next(
            archive.read(name).decode() for name in names if name.endswith(".in")
        )
        output_text = next(
            archive.read(name).decode() for name in names if name.endswith(".out")
        )
    assert input_text == "1 2\n"
    assert output_text == "3\n"

    detail = api.get(f"/api/v1/submissions/{submission['id']}", token=admin).assert_ok()
    assert detail["status"] == "JUDGING"

    renewed = api.post(
        f"/internal/judge/tasks/{submission['id']}/heartbeat",
        token=key,
        json={
            "nodeId": node_id,
            "claimToken": task["claimToken"],
            "runningTasks": 1,
            "protocolVersion": 5,
        },
    ).assert_ok()
    assert renewed["cancel"] is False

    result = {
        "claimToken": task["claimToken"],
        "status": "ACCEPTED",
        "timeUsedMs": 5,
        "memoryUsedKb": 1024,
        "cases": [
            {
                "ordinal": 1,
                "status": "ACCEPTED",
                "timeUsedMs": 5,
                "memoryUsedKb": 1024,
                "message": "x" * 2000,
            }
        ],
    }
    api.post(
        f"/internal/judge/tasks/{submission['id']}/result", token=key, json=result
    ).assert_ok()
    detail = api.get(f"/api/v1/submissions/{submission['id']}", token=admin).assert_ok()
    assert detail["status"] == "ACCEPTED"
    assert len(detail["cases"]) == 1
    assert detail["cases"][0]["message"] == "x" * 1024

    # accepted_count is updated by an AFTER_COMMIT listener; wait for the projection.
    wait_until(
        lambda: (
            lambda value: value if value["acceptedCount"] == 1 else False
        )(api.get(f"/api/v1/problems/{problem['id']}", token=admin).assert_ok()),
        timeout=5,
        description="accepted_count projection",
    )

    # Duplicate delivery is idempotent.
    api.post(
        f"/internal/judge/tasks/{submission['id']}/result", token=key, json=result
    ).assert_ok()
    assert api.get(f"/api/v1/problems/{problem['id']}", token=admin).assert_ok()[
        "acceptedCount"
    ] == 1

    nodes = api.get("/api/v1/admin/judge-nodes", token=admin).assert_ok()
    assert any(node["nodeId"] == node_id for node in nodes)


@pytest.mark.judge
def test_stale_claim_token_and_release(protocol_server):
    api = protocol_server.api()
    admin = protocol_server.login_admin()
    author = register_user(protocol_server, username=unique("release"))
    problem = create_problem_with_case(
        protocol_server, author["token"], title=unique("Release ")
    )
    submission = _submit_cpp(protocol_server, author["token"], problem["id"])
    key = api.post(
        "/api/v1/admin/judge-keys", token=admin, json={"name": unique("release-key-")}
    ).assert_ok()["key"]
    node_id = unique("release-node-")
    _heartbeat(api, key, node_id)
    task = _claim(api, key, node_id)["tasks"][0]

    stale = dict(
        claimToken=task["claimToken"] + "-stale",
        status="ACCEPTED",
        cases=[],
    )
    api.post(
        f"/internal/judge/tasks/{submission['id']}/result", token=key, json=stale
    ).assert_error(1005, status=409)

    api.post(
        f"/internal/judge/tasks/{submission['id']}/release",
        token=key,
        json={"claimToken": task["claimToken"], "reason": "test release"},
    ).assert_ok()
    assert api.get(f"/api/v1/submissions/{submission['id']}", token=admin).assert_ok()[
        "status"
    ] == "PENDING"

    reclaimed = _claim(api, key, node_id)["tasks"]
    assert reclaimed and reclaimed[0]["submissionId"] == submission["id"]
    assert reclaimed[0]["claimToken"] != task["claimToken"]


@pytest.mark.judge
def test_internal_endpoints_require_judge_key(protocol_server):
    api = protocol_server.api()
    api.get("/internal/judge/config").assert_error(1002, status=401)
    api.get("/internal/judge/config", token="jsk_invalid").assert_error(1002, status=401)
    api.post(
        "/internal/judge/tasks/claim",
        json={"nodeId": "x", "languages": ALL_LANGUAGES, "protocolVersion": 5},
    ).assert_error(1002, status=401)


@pytest.mark.judge
def test_bootstrap_rejects_disabled_key(protocol_server):
    api = protocol_server.api()
    admin = protocol_server.login_admin()
    created = api.post(
        "/api/v1/admin/judge-keys", token=admin, json={"name": unique("disabled-key-")}
    ).assert_ok()
    api.patch(
        f"/api/v1/admin/judge-keys/{created['id']}",
        token=admin,
        json={"enabled": False},
    ).assert_ok()
    api.get("/internal/judge/config", token=created["key"]).assert_error(1002, status=401)
