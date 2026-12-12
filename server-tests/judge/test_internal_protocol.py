from __future__ import annotations

import hashlib
import io
import zipfile

import pytest

from support.factories import create_problem_with_case, register_user, submit, unique
from support.proc import wait_until
from support.ws import JudgeWs

ALL_LANGUAGES = ["JAVA", "CPP", "C", "PYTHON3"]


def _bootstrap(api, key: str):
    return api.get("/internal/judge/config", token=key).assert_ok()


def _submit_cpp(server, token: str, problem_id: int):
    return submit(
        server,
        token,
        problem_id,
        language="CPP",
        code="#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<'\\n';}\n",
    )


@pytest.mark.judge
def test_internal_protocol_task_download_progress_and_result(protocol_server):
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
    assert bootstrap["protocolVersion"] == 6
    assert set(bootstrap["requiredLanguages"]) == set(ALL_LANGUAGES)
    assert set(bootstrap["languages"]) == set(ALL_LANGUAGES)

    node_id = unique("node-")
    with JudgeWs(protocol_server, key, node_id) as ws:
        task = ws.wait_task()
        assert task["submissionId"] == submission["id"]
        assert task["problemId"] == problem["id"]
        assert task["claimToken"]
        assert task["language"] == "CPP"
        assert task["timeLimitMs"] == 2000
        assert task["memoryLimitMb"] == 256
        assert len(task["testcaseRefs"]) == 1
        assert "leaseSeconds" not in task
        ref = task["testcaseRefs"][0]
        assert ref["ordinal"] == 1
        assert ref["size"] > 0
        assert len(ref["sha256"]) == 64

        detail = api.get(
            f"/api/v1/submissions/{submission['id']}", token=admin
        ).assert_ok()
        assert detail["status"] == "JUDGING"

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
            input_text = next(
                archive.read(name).decode() for name in names if name.endswith(".in")
            )
            output_text = next(
                archive.read(name).decode() for name in names if name.endswith(".out")
            )
        assert input_text == "1 2\n"
        assert output_text == "3\n"

        ws.progress(task, 1, "ACCEPTED", message="congratulations!")

        def one_progress_item():
            body = api.get(
                "/api/v1/submissions/progress",
                params={"ids": submission["id"]},
            ).assert_ok()
            if body["items"] and body["items"][0]["cases"]:
                return body["items"][0]
            return False

        progress = wait_until(
            one_progress_item,
            timeout=5,
            description="progress endpoint to expose the case",
        )
        assert progress["status"] == "JUDGING"
        assert progress["cases"][0]["ordinal"] == 1

        ws.result(
            task,
            "ACCEPTED",
            cases=[
                {
                    "ordinal": 1,
                    "status": "ACCEPTED",
                    "timeUsedMs": 5,
                    "memoryUsedKb": 1024,
                    "message": "congratulations!",
                }
            ],
        )
        ack = ws.wait_result_ack()
        assert ack["success"] is True

    detail = api.get(f"/api/v1/submissions/{submission['id']}", token=admin).assert_ok()
    assert detail["status"] == "ACCEPTED"
    assert len(detail["cases"]) == 1
    assert detail["cases"][0]["message"] == "congratulations!"

    progress_after = api.get(
        "/api/v1/submissions/progress", params={"ids": submission["id"]}
    ).assert_ok()
    assert progress_after["items"][0]["status"] == "ACCEPTED"
    assert len(progress_after["items"][0]["cases"]) == 1

    wait_until(
        lambda: (
            lambda value: value if value["acceptedCount"] == 1 else False
        )(api.get(f"/api/v1/problems/{problem['id']}", token=admin).assert_ok()),
        timeout=5,
        description="accepted_count projection",
    )


@pytest.mark.judge
def test_stale_token_and_release_are_rejected_and_requeued(protocol_server):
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

    with JudgeWs(protocol_server, key, node_id) as ws:
        task = ws.wait_task()
        stale = dict(task)
        stale["claimToken"] = task["claimToken"] + "-stale"
        ws.send(
            "task_result",
            {
                "submissionId": submission["id"],
                "claimToken": stale["claimToken"],
                "status": "ACCEPTED",
                "timeUsedMs": 1,
                "memoryUsedKb": 1,
                "compileMessage": None,
                "judgeMessage": None,
                "cases": [],
            },
        )
        ack = ws.wait_result_ack()
        assert ack["success"] is False
        assert ack["code"] == 1005

        ws.release(task, "test release")

    wait_until(
        lambda: api.get(
            f"/api/v1/submissions/{submission['id']}", token=author["token"]
        ).assert_ok()["status"] == "PENDING",
        timeout=5,
        description="released task to return to PENDING",
    )
