from __future__ import annotations

import pytest

from support.agent import Agent, AgentOptions
from support.factories import register_user, submit, unique, wait_submission
from support.interactor import (
    CPP_FLOOD_STDOUT,
    INTERACTOR_DRAIN,
    INTERACTOR_FLOOD,
    interactive_problem,
)
from support.server import ServerOptions

CPP_READ_ALL = r"""
#include <iostream>
#include <chrono>
#include <thread>
int main() {
    char buffer[1024];
    for (int i = 0; i < 4; i++) std::cin.read(buffer, sizeof(buffer));
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    return 0;
}
"""


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_and_contestant_output_limits(server_factory, run_dir):
    server = server_factory.start(
        ServerOptions(
            name=unique("interactor-outlimit-"),
            db_name=unique("ioj_test_interactor_outlimit_"),
        )
    )
    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(
            name=unique("interactor-outlimit-agent-"),
            node_id=unique("interactor-outlimit-node-"),
            concurrency=1,
            box_id_start=201,
            box_id_count=2,
            extra_yaml={"ioj": {"judge": {"max-output-bytes": 1024}}},
        ),
    )
    agent.start()
    try:
        author = register_user(server, username=unique("iolimit"))
        _, interactor_problem = interactive_problem(
            server,
            INTERACTOR_FLOOD,
            output_text="",
            title=unique("Interactor Flood "),
        )
        submission = submit(
            server,
            author["token"],
            interactor_problem["id"],
            language="CPP",
            code=CPP_READ_ALL,
        )
        detail = wait_submission(
            server, submission["id"], author["token"], timeout=120
        )
        assert detail["status"] == "CHECKER_ERROR", detail
        assert "output limit" in (detail["judgeMessage"] or "").lower()

        _, contestant_problem = interactive_problem(
            server,
            INTERACTOR_DRAIN,
            output_text="",
            title=unique("Contestant Flood "),
        )
        submission = submit(
            server,
            author["token"],
            contestant_problem["id"],
            language="CPP",
            code=CPP_FLOOD_STDOUT,
        )
        detail = wait_submission(
            server, submission["id"], author["token"], timeout=120
        )
        assert detail["status"] == "OUTPUT_LIMIT_EXCEEDED", detail
        assert detail["judgeMessage"] == "Output Limit Exceeded"
    finally:
        agent.stop()
