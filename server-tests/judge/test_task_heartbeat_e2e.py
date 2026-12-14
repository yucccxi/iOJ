from __future__ import annotations

import secrets

import pytest

from support import settings
from support.agent import Agent, AgentOptions
from support.factories import (
    create_problem_with_case,
    register_user,
    submit,
    unique,
    wait_submission,
)
from support.server import Server, ServerOptions
from support.throttle_proxy import ThrottleProxy

pytestmark = pytest.mark.e2e


def _start_server(server_factory, *, extra_yaml: dict | None = None) -> Server:
    name = unique("heartbeat-e2e-")
    return server_factory.start(
        ServerOptions(
            name=name,
            db_name=settings.test_db_name(name.replace("-", "_")),
            initial_lease_ms=1_000,
            lease_scan_interval_ms=100,
            task_heartbeat_interval_ms=300,
            task_heartbeat_lease_ms=2_000,
            setup_max_ms=60_000,
            max_attempts=1,
            extra_yaml=extra_yaml or {},
        )
    )


def _start_agent(server: Server, run_dir, *, server_url: str | None = None) -> Agent:
    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(
            name=unique("heartbeat-agent-"),
            node_id=unique("heartbeat-agent-node-"),
            concurrency=1,
            server_url=server_url,
            extra_yaml={"ioj": {"agent": {"request-timeout-seconds": 60}}},
        ),
    )
    agent.start()
    return agent


def test_slow_testcase_download_keeps_lease_alive(server_factory, run_dir):
    """The original regression: a cold-cache download longer than the initial lease."""
    server = _start_server(server_factory)
    proxy = ThrottleProxy("127.0.0.1", server.port, bytes_per_second=32 * 1024).start()
    agent = None
    try:
        agent = _start_agent(server, run_dir, server_url=proxy.base_url)
        author = register_user(server, username=unique("hbdownload"))
        # Random hex keeps the ZIP from compressing to almost nothing. The program only reads the
        # first two integers and ignores the rest.
        input_text = "1 2\n" + secrets.token_hex(512 * 1024)
        problem = create_problem_with_case(
            server,
            author["token"],
            title=unique("Heartbeat Download "),
            input_text=input_text,
            output_text="3\n",
        )
        submission = submit(server, author["token"], problem["id"])
        detail = wait_submission(server, submission["id"], author["token"], timeout=60)
        assert detail["status"] == "ACCEPTED", detail
        assert "多次领取" not in (detail.get("judgeMessage") or "")
    finally:
        if agent is not None:
            agent.stop()
        proxy.stop()


def test_slow_compile_keeps_lease_alive(server_factory, run_dir):
    """Fallback for environments where the throttling proxy is unavailable."""
    server = _start_server(
        server_factory,
        extra_yaml={
            "ioj": {
                "judge": {
                    "languages": {
                        "CPP": {
                            "compile-command": "/bin/sleep 3",
                        }
                    }
                }
            }
        },
    )
    agent = None
    try:
        agent = _start_agent(server, run_dir)
        author = register_user(server, username=unique("hbcompile"))
        problem = create_problem_with_case(
            server, author["token"], title=unique("Heartbeat Compile ")
        )
        submission = submit(server, author["token"], problem["id"])
        detail = wait_submission(server, submission["id"], author["token"], timeout=30)
        assert detail["status"] != "SYSTEM_ERROR", detail
        assert "多次领取" not in (detail.get("judgeMessage") or "")
    finally:
        if agent is not None:
            agent.stop()
