from __future__ import annotations

import time
from pathlib import Path

import pytest

from support.agent import Agent, AgentOptions
from support.factories import register_user, submit, unique, wait_submission
from support.interactor import CPP_ADD, CPP_LONG_WAIT, MODE_INTERACTOR, interactive_problem
from support.proc import wait_until
from support.server import ServerOptions


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_lease_cancellation_cleans_up_running_interactive_task(server_factory, run_dir):
    server = server_factory.start(
        ServerOptions(
            name=unique("interactive-cancel-"),
            db_name=unique("ioj_test_interactive_cancel_"),
            initial_lease_ms=2_000,
            lease_scan_interval_ms=100,
            task_heartbeat_interval_ms=0,
            max_attempts=1,
        )
    )
    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(
            name=unique("interactive-cancel-agent-"),
            node_id=unique("interactive-cancel-node-"),
            concurrency=1,
            box_id_start=401,
            box_id_count=2,
        ),
    )
    agent.start()
    try:
        author, problem = interactive_problem(
            server,
            MODE_INTERACTOR,
            output_text="ac",
            title=unique("Interactive Cancel "),
        )
        submission = submit(
            server,
            author["token"],
            problem["id"],
            language="CPP",
            code=CPP_LONG_WAIT,
        )
        detail = wait_submission(server, submission["id"], author["token"], timeout=30)
        assert detail["status"] == "SYSTEM_ERROR", detail
        assert detail["cases"] == []

        # The cancelled task must release its slot and both boxes quickly enough for the next
        # interactive submission to finish normally.
        started = time.monotonic()
        follow_up = submit(
            server,
            author["token"],
            problem["id"],
            language="CPP",
            code=CPP_ADD,
        )
        # The reused problem's interactor is MODE_INTERACTOR with output ac, so CPP_ADD is valid.
        detail = wait_submission(server, follow_up["id"], author["token"], timeout=30)
        elapsed = time.monotonic() - started
        assert detail["status"] == "ACCEPTED", detail
        assert elapsed < 20, f"cancelled interactive task held resources for {elapsed:.1f}s"
        assert not Path("/var/lib/isolate/401").exists()
        assert not Path("/var/lib/isolate/402").exists()
    finally:
        agent.stop()


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_ws_disconnect_cancels_and_cleans_up_interactive_task(server_factory, run_dir):
    server = server_factory.start(
        ServerOptions(
            name=unique("interactive-disconnect-"),
            db_name=unique("ioj_test_interactive_disconnect_"),
            initial_lease_ms=300_000,
            lease_scan_interval_ms=30_000,
        )
    )
    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(
            name=unique("interactive-disconnect-agent-"),
            node_id=unique("interactive-disconnect-node-"),
            concurrency=1,
            box_id_start=421,
            box_id_count=2,
        ),
    )
    agent.start()
    try:
        author, problem = interactive_problem(
            server,
            MODE_INTERACTOR,
            output_text="ac",
            title=unique("Interactive Disconnect "),
        )
        submit(
            server,
            author["token"],
            problem["id"],
            language="CPP",
            code=CPP_LONG_WAIT,
        )
        wait_until(
            lambda: Path("/var/lib/isolate/421").exists()
            and Path("/var/lib/isolate/422").exists(),
            timeout=30,
            description="both interactive boxes to be initialized",
        )
        server.stop()
        wait_until(
            lambda: not Path("/var/lib/isolate/421").exists()
            and not Path("/var/lib/isolate/422").exists(),
            timeout=20,
            description="disconnected interactive task to clean up both boxes",
        )
    finally:
        agent.stop()
