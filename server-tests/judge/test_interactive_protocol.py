from __future__ import annotations

import pytest
from websockets.exceptions import ConnectionClosedError

from support import settings
from support.factories import (
    create_interactive_problem,
    create_problem_with_case,
    register_user,
    submit,
    unique,
)
from support.ws import JudgeWs

INTERACTOR = "int main() { return 0; }\n"


def _create_key(server):
    return server.api().post(
        "/api/v1/admin/judge-keys",
        token=server.login_admin(),
        json={"name": unique("interactive-proto-key-")},
    ).assert_ok()["key"]


@pytest.mark.judge
def test_bootstrap_v8_and_judge_task_carries_problem_type_and_interactor(protocol_server):
    server = protocol_server
    api = server.api()
    author = register_user(server, username=unique("iprotocol"))
    key = _create_key(server)

    bootstrap = api.get("/internal/judge/config", token=key).assert_ok()
    assert bootstrap["protocolVersion"] == 8
    assert "checkerEnabled" not in bootstrap
    assert bootstrap["checkerProbeCommands"]
    assert bootstrap["interactorProbeCommands"]
    assert set(bootstrap["requiredLanguages"]) == {"JAVA", "CPP", "C", "PYTHON3"}

    standard_problem = create_problem_with_case(
        server, author["token"], title=unique("ProtoStd "), problem_type="STANDARD"
    )
    standard_submission = submit(server, author["token"], standard_problem["id"])

    interactive_problem = create_interactive_problem(
        server,
        author["token"],
        INTERACTOR,
        title=unique("ProtoInt "),
        input_text="1 2\n",
        output_text="ac\n",
    )
    interactive_submission = submit(server, author["token"], interactive_problem["id"])

    with JudgeWs(server, key, unique("interactive-proto-node-")) as ws:
        task = ws.wait_task(timeout=10)
        assert task["submissionId"] == standard_submission["id"]
        assert task["problemType"] == "STANDARD"
        assert task.get("interactorCode") is None
        assert task.get("checkerCode") is None
        ws.result(task, "ACCEPTED")
        assert ws.wait_result_ack()["success"] is True

        task = ws.wait_task(timeout=10)
        assert task["submissionId"] == interactive_submission["id"]
        assert task["problemType"] == "INTERACTIVE"
        assert task["interactorCode"] == INTERACTOR
        assert task.get("checkerCode") is None
        ws.result(task, "ACCEPTED")
        assert ws.wait_result_ack()["success"] is True


@pytest.mark.judge
def test_v7_hello_is_rejected_after_protocol_v8_upgrade(protocol_server):
    server = protocol_server
    key = _create_key(server)
    ws = JudgeWs(server, key, unique("interactive-proto-v7-"))
    ws.connect()
    try:
        ws.hello(protocol_version=7)
        with pytest.raises(ConnectionClosedError) as excinfo:
            ws.recv(timeout=5)
        assert "协议版本不匹配" in str(excinfo.value)
        assert excinfo.value.rcvd is not None
        assert excinfo.value.rcvd.code == 1008
        assert settings.PROTOCOL_VERSION == 8
    finally:
        ws.close()
