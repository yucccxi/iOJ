from __future__ import annotations

import os
import shutil
from pathlib import Path

import pytest

from support.agent import Agent, AgentOptions


@pytest.mark.judge
def test_agent_refuses_to_start_when_a_toolchain_probe_fails(default_server, run_dir):
    work_dir = run_dir / "broken-toolchain"
    bin_dir = work_dir / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    for name in ("java", "javac", "python3", "gcc"):
        source = shutil.which(name)
        assert source, name
        target = bin_dir / name
        if not target.exists():
            os.symlink(source, target)

    # The agent's startup check only needs an executable path. A stub lets this test
    # exercise toolchain-probe failure without requiring a real Isolate installation
    # in the API test job.
    fake_isolate = work_dir / "fake-isolate"
    fake_isolate.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    fake_isolate.chmod(0o755)

    agent = Agent(
        default_server,
        run_dir,
        options=AgentOptions(
            name="broken-agent",
            node_id="broken-node",
            isolate_binary=str(fake_isolate),
            extra_env={"PATH": str(bin_dir)},
        ),
    )
    agent.start(wait_online=False)
    exit_code = agent.wait_exit(timeout=30)
    assert exit_code == 78, agent.log_tail()
    assert "g++" in agent.log_tail() or "CPP" in agent.log_tail()
    agent.stop()


@pytest.mark.judge
def test_agent_refuses_to_start_with_missing_isolate_binary(default_server, run_dir):
    agent = Agent(
        default_server,
        run_dir,
        options=AgentOptions(
            name="missing-isolate",
            node_id="missing-isolate-node",
            isolate_binary="/nonexistent/isolate",
        ),
    )
    agent.start(wait_online=False)
    exit_code = agent.wait_exit(timeout=30)
    assert exit_code != 0, agent.log_tail()
    agent.stop()
