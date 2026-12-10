from __future__ import annotations

import os
import stat
from pathlib import Path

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
from support.server import ServerOptions


@pytest.mark.e2e
@pytest.mark.isolate
def test_isolate_command_is_built_with_limits_and_paths(server_factory, run_dir):
    server = server_factory.start(
        ServerOptions(name="isolate-command", db_name=settings.test_db_name("isolate_command"))
    )
    author = register_user(server, username=unique("isolatecmd"))
    problem = create_problem_with_case(
        server,
        author["token"],
        title=unique("Isolate Command "),
        time_limit_ms=1234,
        memory_limit_mb=128,
    )

    log_path = run_dir / "isolate-command" / "isolate-argv.log"
    log_path.parent.mkdir(parents=True, exist_ok=True)
    wrapper = run_dir / "isolate-command" / "isolate-wrapper.sh"
    wrapper.write_text(
        "#!/bin/sh\n"
        f'printf "%s\\n" "$*" >> "{log_path}"\n'
        'exec /usr/bin/isolate "$@"\n',
        encoding="utf-8",
    )
    wrapper.chmod(wrapper.stat().st_mode | stat.S_IXUSR)

    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(
            name="isolate-command-agent",
            node_id="isolate-command-node",
            isolate_binary=str(wrapper),
        ),
    )
    agent.start()
    try:
        submission = submit(
            server,
            author["token"],
            problem["id"],
            language="CPP",
            code="#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b;}\n",
        )
        detail = wait_submission(
            server, submission["id"], author["token"], timeout=120
        )
        assert detail["status"] == "ACCEPTED", detail
    finally:
        agent.stop()

    commands = log_path.read_text(encoding="utf-8").splitlines()
    assert commands
    assert any("--version" in command for command in commands)
    combined = "\n".join(commands)
    assert "--cg" in combined
    assert "--box-id=" in combined
    assert "--time=1.23" in combined
    assert "--cg-mem=147456" in combined
    assert "--processes=1" in combined
    # Compile/run commands are executed from the translated /box directory.
    assert "--dir=/box=" in combined
    assert "--run -- /box/main" in combined
