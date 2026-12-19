from __future__ import annotations

import pytest

from support.agent import Agent, AgentOptions
from support.factories import (
    create_problem,
    register_user,
    replace_testcases,
    submit,
    submit_problem,
    unique,
    wait_submission,
)
from support.interactor import CPP_ADD, MODE_INTERACTOR, interactive_problem
from support.server import ServerOptions


@pytest.mark.judge
def test_agent_rejects_box_count_below_two_with_exit_78(default_server, run_dir):
    node_id = unique("too-few-boxes-")
    agent = Agent(
        default_server,
        run_dir,
        options=AgentOptions(
            name=unique("too-few-boxes-agent-"),
            node_id=node_id,
            extra_yaml={"ioj": {"judge": {"isolate": {"box-id-count": 1}}}},
        ),
    )
    agent.start(wait_online=False)
    exit_code = agent.wait_exit(timeout=30)
    log = agent.log_tail(200)
    assert exit_code == 78, log
    assert "box-id-count" in log
    assert "2" in log
    nodes = default_server.api().get(
        "/api/v1/admin/judge-nodes", token=default_server.login_admin()
    ).assert_ok()
    assert all(node.get("nodeId") != node_id for node in nodes)
    agent.stop()


@pytest.mark.judge
def test_agent_rejects_failing_or_missing_probe_commands(server_factory, run_dir):
    server = server_factory.start(
        ServerOptions(
            name=unique("bad-probes-"),
            db_name=unique("ioj_test_bad_probes"),
            extra_yaml={
                "ioj": {
                    "judge": {
                        "checker": {"probe-commands": ["/bin/false"]},
                        "interactor": {"probe-commands": []},
                    }
                }
            },
        )
    )
    node_id = unique("bad-probes-node-")
    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(name=unique("bad-probes-agent-"), node_id=node_id),
    )
    agent.start(wait_online=False)
    exit_code = agent.wait_exit(timeout=30)
    log = agent.log_tail(200)
    assert exit_code == 78, log
    assert "CHECKER" in log
    assert "INTERACTOR" in log
    agent.stop()


@pytest.mark.e2e
@pytest.mark.isolate
def test_removed_checker_interactor_enabled_flags_are_ignored(server_factory, run_dir):
    server = server_factory.start(
        ServerOptions(
            name=unique("e2e-enabled-flag-"),
            db_name=unique("ioj_test_e2e_enabled_flag_"),
        )
    )
    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(
            name=unique("e2e-enabled-flag-agent-"),
            node_id=unique("e2e-enabled-flag-node-"),
            concurrency=1,
            box_id_start=301,
            box_id_count=2,
            extra_yaml={
                "ioj": {
                    "judge": {
                        "checker": {"enabled": False},
                        "interactor": {"enabled": False},
                    }
                }
            },
        ),
    )
    agent.start()
    try:
        author = register_user(server, username=unique("iflag"))
        checker_problem = create_problem(
            server, author["token"], title=unique("Enabled Flag Checker ")
        )
        replace_testcases(
            server,
            author["token"],
            checker_problem["id"],
            [{"input": "1 2\n", "output": "3\n"}],
        )
        server.api().put(
            f"/api/v1/problems/{checker_problem['id']}/checker",
            token=author["token"],
            json={"code": "#include <fstream>\nint main(){std::ifstream o(\"output.txt\");int x;o>>x;return x==3?0:1;}\n"},
        ).assert_ok()
        submit_problem(server, author["token"], checker_problem["id"])
        checker_submission = submit(
            server,
            author["token"],
            checker_problem["id"],
            language="PYTHON3",
            code="print(3)\n",
        )
        detail = wait_submission(
            server, checker_submission["id"], author["token"], timeout=120
        )
        assert detail["status"] == "ACCEPTED", detail

        int_author, int_problem = interactive_problem(
            server,
            MODE_INTERACTOR,
            output_text="ac",
            title=unique("Enabled Flag Interactive "),
        )
        int_submission = submit(
            server,
            int_author["token"],
            int_problem["id"],
            language="CPP",
            code=CPP_ADD,
        )
        detail = wait_submission(
            server, int_submission["id"], int_author["token"], timeout=120
        )
        assert detail["status"] == "ACCEPTED", detail
    finally:
        agent.stop()
