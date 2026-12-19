from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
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
from support.http import ApiClient
from support.interactor import MODE_INTERACTOR, interactive_problem
from support.server import ServerOptions

CPP_WITH_DELAY = r"""
#include <iostream>
#include <chrono>
#include <thread>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    std::this_thread::sleep_for(std::chrono::milliseconds(100));
    std::cout << (a + b) << std::endl;
    return 0;
}
"""

CONCURRENCY = 4
BOX_START = 501
BOX_COUNT = 8
INTERACTIVE_TASKS = 8
STANDARD_TASKS = 4


@pytest.mark.stress
@pytest.mark.e2e
@pytest.mark.isolate
def test_mixed_concurrent_interactive_and_standard_submissions(server_factory, run_dir):
    name = unique("interactor-stress-")
    server = server_factory.start(
        ServerOptions(
            name=name,
            db_name=settings.test_db_name(name.replace("-", "_")),
            initial_lease_ms=300_000,
            lease_scan_interval_ms=30_000,
        )
    )
    agent = Agent(
        server,
        run_dir,
        options=AgentOptions(
            name=unique("interactor-stress-agent-"),
            node_id=unique("interactor-stress-node-"),
            concurrency=CONCURRENCY,
            box_id_start=BOX_START,
            box_id_count=BOX_COUNT,
        ),
    )
    agent.start()
    try:
        author = register_user(server, username=unique("istress"))
        _, interactive = interactive_problem(
            server,
            MODE_INTERACTOR,
            output_text="ac",
            title=unique("Stress Interactive "),
        )
        standard = create_problem_with_case(
            server,
            author["token"],
            title=unique("Stress Standard "),
            input_text="1 2\n",
            output_text="3\n",
        )

        def make_submission(index: int) -> int:
            api = ApiClient(server.base_url)
            try:
                if index < INTERACTIVE_TASKS:
                    response = api.post(
                        "/api/v1/submissions",
                        token=author["token"],
                        json={
                            "problemId": interactive["id"],
                            "language": "CPP",
                            "code": CPP_WITH_DELAY,
                        },
                    )
                else:
                    response = api.post(
                        "/api/v1/submissions",
                        token=author["token"],
                        json={
                            "problemId": standard["id"],
                            "language": "CPP",
                            "code": "#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<'\\n';}\n",
                        },
                    )
                return response.assert_ok()["id"]
            finally:
                api.close()

        total = INTERACTIVE_TASKS + STANDARD_TASKS
        with ThreadPoolExecutor(max_workers=total) as pool:
            ids = list(pool.map(make_submission, range(total)))
        for submission_id in ids:
            detail = wait_submission(
                server, submission_id, author["token"], timeout=120
            )
            assert detail["status"] == "ACCEPTED", detail

        for offset in range(BOX_COUNT):
            assert not Path(f"/var/lib/isolate/{BOX_START + offset}").exists()

        # The agent remains healthy after the burst.
        follow_up = submit(
            server,
            author["token"],
            interactive["id"],
            language="CPP",
            code=CPP_WITH_DELAY,
        )
        detail = wait_submission(server, follow_up["id"], author["token"], timeout=120)
        assert detail["status"] == "ACCEPTED", detail
    finally:
        agent.stop()
