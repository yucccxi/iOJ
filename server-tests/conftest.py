from __future__ import annotations

from pathlib import Path

import pytest

from support import settings
from support.agent import Agent, AgentOptions
from support.docker_mysql import MySqlServer, start_mysql
from support.http import ApiClient
from support.server import Server, ServerOptions
from support.smtp import FakeSmtp


class ServerFactory:
    def __init__(self, mysql: MySqlServer, run_dir: Path) -> None:
        self.mysql = mysql
        self.run_dir = run_dir
        self.servers: list[Server] = []

    def start(
        self,
        options: ServerOptions,
        *,
        reuse_database: bool = False,
    ) -> Server:
        server = Server(self.mysql, options, self.run_dir)
        server.start(reuse_database=reuse_database)
        self.servers.append(server)
        return server

    def close(self) -> None:
        for server in reversed(self.servers):
            try:
                server.close()
            except Exception:  # noqa: BLE001 - teardown must not mask test failures
                pass


@pytest.fixture(scope="session")
def run_dir() -> Path:
    path = settings.ARTIFACTS_DIR / settings.RUN_ID
    path.mkdir(parents=True, exist_ok=True)
    return path


@pytest.fixture(scope="session")
def mysql_server() -> MySqlServer:
    server = start_mysql()
    yield server
    server.stop()


@pytest.fixture(scope="session")
def smtp_server() -> FakeSmtp:
    smtp = FakeSmtp().start()
    yield smtp
    smtp.stop()


@pytest.fixture(scope="session")
def server_factory(mysql_server: MySqlServer, run_dir: Path) -> ServerFactory:
    factory = ServerFactory(mysql_server, run_dir)
    yield factory
    factory.close()


@pytest.fixture(scope="session")
def default_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(ServerOptions(name="default", db_name=settings.test_db_name("default")))


@pytest.fixture(scope="session")
def auth_server(server_factory: ServerFactory, smtp_server: FakeSmtp) -> Server:
    return server_factory.start(
        ServerOptions(
            name="auth",
            db_name=settings.test_db_name("auth"),
            captcha=True,
            email=True,
            openapi=True,
            smtp_port=smtp_server.port,
            extra_yaml={
                "ioj": {
                    "email-code": {
                        "resend-interval-seconds": 1,
                        "max-per-hour": 3,
                        "max-attempts": 3,
                        "ttl-minutes": 10,
                    },
                    "captcha": {
                        "issue-per-minute-per-ip": 100,
                        "issue-per-hour-per-ip": 1000,
                    },
                }
            },
        )
    )


@pytest.fixture()
def lease_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(
            name="lease",
            db_name=settings.test_db_name("lease"),
            initial_lease_ms=2_000,
            lease_scan_interval_ms=250,
            max_attempts=3,
        )
    )


@pytest.fixture(scope="session")
def progress_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(
            name="progress",
            db_name=settings.test_db_name("progress"),
            initial_lease_ms=5_000,
            lease_scan_interval_ms=200,
            completed_progress_retention_ms=1_000,
            progress_cleanup_interval_ms=100,
        )
    )


@pytest.fixture(scope="session")
def limits_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(
            name="limits",
            db_name=settings.test_db_name("limits"),
            max_testcase_bytes=64,
            max_code_length=32,
            max_testcases=2,
        )
    )


@pytest.fixture(scope="session")
def review_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(
            name="review",
            db_name=settings.test_db_name("review"),
            auto_publish=False,
        )
    )


@pytest.fixture(scope="session")
def captcha_limit_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(
            name="captcha-limit",
            db_name=settings.test_db_name("captcha_limit"),
            captcha=True,
            extra_yaml={
                "ioj": {
                    "captcha": {
                        "issue-per-minute-per-ip": 2,
                        "issue-per-hour-per-ip": 100,
                    }
                }
            },
        )
    )


@pytest.fixture(scope="session")
def submission_rate_limit_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(
            name="submission-rate-limit",
            db_name=settings.test_db_name("submission_rate_limit"),
            extra_yaml={
                "ioj": {
                    "submission": {
                        "rate-limit": {
                            "enabled": True,
                            "min-interval-seconds": 2,
                        }
                    }
                }
            },
        )
    )


@pytest.fixture(scope="session")
def submission_rate_limit_stress_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(
            name="submission-rate-limit-stress",
            db_name=settings.test_db_name("submission_rate_limit_stress"),
            extra_yaml={
                "ioj": {
                    "submission": {
                        "rate-limit": {
                            "enabled": True,
                            "min-interval-seconds": 30,
                        }
                    }
                }
            },
        )
    )


@pytest.fixture()
def stress_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(
            name="stress",
            db_name=settings.test_db_name("stress"),
            initial_lease_ms=300_000,
            lease_scan_interval_ms=30_000,
        )
    )


@pytest.fixture(scope="session")
def queue_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(name="queue", db_name=settings.test_db_name("queue"))
    )


@pytest.fixture(scope="session")
def protocol_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(
        ServerOptions(name="protocol", db_name=settings.test_db_name("protocol"))
    )


@pytest.fixture(scope="session")
def e2e_server(server_factory: ServerFactory) -> Server:
    return server_factory.start(ServerOptions(name="e2e", db_name=settings.test_db_name("e2e")))


@pytest.fixture(scope="session")
def judge_agent(e2e_server: Server, run_dir: Path) -> Agent:
    agent = Agent(
        e2e_server,
        run_dir,
        options=AgentOptions(
            name="judge-agent",
            node_id="judge-e2e",
            concurrency=2,
        ),
    )
    agent.start()
    yield agent
    agent.stop()


@pytest.fixture()
def admin_token(default_server: Server) -> str:
    return default_server.login_admin()


@pytest.fixture()
def client(default_server: Server) -> ApiClient:
    api = default_server.api()
    yield api


@pytest.fixture()
def db(default_server: Server):
    assert default_server.db is not None
    return default_server.db


@pytest.fixture()
def clean_db(db):
    db.reset()
    yield db


def pytest_configure(config: pytest.Config) -> None:
    config.addinivalue_line("markers", "api: public HTTP API tests")
    config.addinivalue_line("markers", "e2e: needs judge-agent and Isolate")
