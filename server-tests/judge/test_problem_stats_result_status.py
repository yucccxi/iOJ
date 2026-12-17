from __future__ import annotations

import time

import pytest

from support import settings
from support.factories import (
    create_problem,
    register_user,
    replace_testcases,
    set_problem_status,
    submit,
    submit_problem,
    unique,
)
from support.proc import wait_until
from support.server import ServerOptions
from support.ws import JudgeWs


ACCEPTED_CASE = {
    "ordinal": 1,
    "status": "ACCEPTED",
    "timeUsedMs": 1,
    "memoryUsedKb": 1024,
}


@pytest.mark.judge
def test_submission_counters_follow_problem_status_at_event_time(server_factory):
    server = server_factory.start(
        ServerOptions(
            name=unique("problem-stats"),
            db_name=settings.test_db_name(unique("problem_stats")),
        )
    )
    api = server.api()
    author = register_user(server, username=unique("statsauthor"))
    submitter = register_user(server, username=unique("statssubmitter"))
    admin = server.login_admin()

    problem = create_problem(server, author["token"], title=unique("Stats "))
    pid = problem["id"]
    replace_testcases(
        server, author["token"], pid, [{"input": "1\n", "output": "1\n"}]
    )

    key = api.post(
        "/api/v1/admin/judge-keys", token=admin, json={"name": unique("stats-key-")}
    ).assert_ok()["key"]
    with JudgeWs(server, key, unique("stats-node-"), max_concurrency=3) as ws:
        # 1. DRAFT submission: allowed for author, submit_count 0 and an AC result does not
        # increment accepted_count while the problem is still a draft.
        draft_submission = submit(server, author["token"], pid)
        assert draft_submission["status"] == "PENDING"
        assert (
            api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()["submitCount"]
            == 0
        )
        task = ws.wait_task()
        assert task["submissionId"] == draft_submission["id"]
        ws.result(task, "ACCEPTED", cases=[ACCEPTED_CASE])
        assert ws.wait_result_ack()["success"] is True
        time.sleep(0.3)
        detail = api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()
        assert detail["status"] == "DRAFT"
        assert detail["submitCount"] == 0
        assert detail["acceptedCount"] == 0

        # 2. PUBLISHED submission: submit_count increments and an AC result increments
        # accepted_count.
        assert submit_problem(server, author["token"], pid)["status"] == "PUBLISHED"
        published_submission = submit(server, submitter["token"], pid)
        assert (
            api.get(f"/api/v1/problems/{pid}").assert_ok()["submitCount"]
            == 1
        )
        task = ws.wait_task()
        assert task["submissionId"] == published_submission["id"]
        ws.result(task, "ACCEPTED", cases=[ACCEPTED_CASE])
        assert ws.wait_result_ack()["success"] is True
        wait_until(
            lambda: (
                lambda body: body if body["acceptedCount"] == 1 else False
            )(api.get(f"/api/v1/problems/{pid}").assert_ok()),
            timeout=5,
            description="published submission increments accepted_count",
        )
        detail = api.get(f"/api/v1/problems/{pid}").assert_ok()
        assert detail["submitCount"] == 1
        assert detail["acceptedCount"] == 1

        # 3. The problem is moved back to DRAFT while the published submission is still
        # judging; submit_count counted it, but the AC result sees the current DRAFT status
        # and does not increment accepted_count.
        third_submission = submit(server, submitter["token"], pid)
        assert api.get(f"/api/v1/problems/{pid}").assert_ok()["submitCount"] == 2
        task = ws.wait_task()
        assert task["submissionId"] == third_submission["id"]
        set_problem_status(server, author["token"], pid, "DRAFT")
        ws.result(task, "ACCEPTED", cases=[ACCEPTED_CASE])
        assert ws.wait_result_ack()["success"] is True
        time.sleep(0.3)
        detail = api.get(f"/api/v1/problems/{pid}", token=author["token"]).assert_ok()
        assert detail["status"] == "DRAFT"
        assert detail["submitCount"] == 2
        assert detail["acceptedCount"] == 1
