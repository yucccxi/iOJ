from __future__ import annotations

import os
import secrets
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path

import pymysql

from . import settings
from .proc import wait_until


class DockerUnavailable(RuntimeError):
    pass


@dataclass
class MySqlServer:
    host: str
    port: int
    user: str
    password: str
    root_password: str
    managed: bool
    project: str | None = None
    compose_file: Path | None = None
    container_id: str | None = None

    def connect(self, database: str | None = None, *, autocommit: bool = True):
        return pymysql.connect(
            host=self.host,
            port=self.port,
            user=self.user,
            password=self.password,
            database=database,
            charset="utf8mb4",
            autocommit=autocommit,
            client_flag=pymysql.constants.CLIENT.MULTI_STATEMENTS,
            connect_timeout=5,
            read_timeout=30,
            write_timeout=30,
        )

    def admin_connection(self):
        return self.connect(None)

    def create_database(self, name: str) -> None:
        if not name.startswith(settings.MYSQL_TEST_PREFIX):
            raise ValueError(f"refusing to manage non-test database {name!r}")
        with self.admin_connection() as conn:
            with conn.cursor() as cur:
                cur.execute(f"DROP DATABASE IF EXISTS `{name}`")
                # Inherit the server collation. Forcing a different collation here makes
                # string literals (connection collation) and table columns disagree in
                # UNION queries such as the catalog search.
                cur.execute(f"CREATE DATABASE `{name}` CHARACTER SET utf8mb4")

    def drop_database(self, name: str) -> None:
        if not name.startswith(settings.MYSQL_TEST_PREFIX):
            raise ValueError(f"refusing to drop non-test database {name!r}")
        with self.admin_connection() as conn:
            with conn.cursor() as cur:
                cur.execute(f"DROP DATABASE IF EXISTS `{name}`")

    def execute(self, sql: str, params: tuple | list | None = None):
        with self.admin_connection() as conn:
            with conn.cursor() as cur:
                cur.execute(sql, params)
                return cur.fetchall()

    def version(self) -> str:
        with self.admin_connection() as conn:
            with conn.cursor() as cur:
                cur.execute("SELECT VERSION()")
                return str(cur.fetchone()[0])

    def stop(self) -> None:
        if not self.managed or self.project is None or self.compose_file is None:
            return
        env = os.environ.copy()
        env.update(
            {
                "IOJ_TEST_MYSQL_PORT": str(self.port),
                "IOJ_TEST_MYSQL_IMAGE": settings.MYSQL_IMAGE,
                "IOJ_TEST_MYSQL_ROOT_PASSWORD": self.root_password,
            }
        )
        subprocess.run(
            [
                "docker",
                "compose",
                "-p",
                self.project,
                "-f",
                str(self.compose_file),
                "down",
                "-v",
                "--remove-orphans",
            ],
            cwd=self.compose_file.parent,
            env=env,
            text=True,
            capture_output=True,
            timeout=120,
        )


def _docker_available() -> tuple[bool, str]:
    try:
        result = subprocess.run(
            ["docker", "info", "--format", "{{.ServerVersion}}"],
            text=True,
            capture_output=True,
            timeout=20,
        )
    except FileNotFoundError:
        return False, "docker executable not found"
    except subprocess.TimeoutExpired:
        return False, "docker info timed out"
    if result.returncode != 0:
        return False, (result.stderr or result.stdout).strip()
    return True, result.stdout.strip()


def _compose_up(project: str, compose_file: Path, env: dict[str, str]) -> None:
    command = [
        "docker",
        "compose",
        "-p",
        project,
        "-f",
        str(compose_file),
        "up",
        "-d",
        "--wait",
        "--wait-timeout",
        "180",
    ]
    try:
        result = subprocess.run(
            command,
            cwd=compose_file.parent,
            env=env,
            text=True,
            capture_output=True,
            timeout=300,
        )
    except subprocess.TimeoutExpired as exc:
        raise DockerUnavailable("docker compose up timed out") from exc
    if result.returncode != 0:
        logs = subprocess.run(
            [
                "docker",
                "compose",
                "-p",
                project,
                "-f",
                str(compose_file),
                "logs",
                "--no-color",
            ],
            cwd=compose_file.parent,
            env=env,
            text=True,
            capture_output=True,
            timeout=60,
        )
        raise DockerUnavailable(
            "docker compose up failed:\n"
            + (result.stderr or result.stdout).strip()
            + "\n--- compose logs ---\n"
            + (logs.stdout or logs.stderr).strip()
        )


def start_mysql() -> MySqlServer:
    """Use an external MySQL when IOJ_TEST_DB_* is set, otherwise start a Docker one."""
    if settings.external_mysql():
        host = os.environ["IOJ_TEST_DB_HOST"]
        port = int(os.environ.get("IOJ_TEST_DB_PORT", "3306"))
        user = os.environ.get("IOJ_TEST_DB_USER", "root")
        password = os.environ.get("IOJ_TEST_DB_PASSWORD", settings.MYSQL_ROOT_PASSWORD)
        server = MySqlServer(
            host=host,
            port=port,
            user=user,
            password=password,
            root_password=password,
            managed=False,
        )
        wait_until(
            lambda: server.version(),
            timeout=30,
            interval=0.5,
            description=f"external MySQL at {host}:{port}",
        )
        return server

    available, detail = _docker_available()
    if not available:
        raise DockerUnavailable(
            "Docker is not usable from this process. "
            "Make sure the user is in the docker group (re-login after usermod), "
            "or export IOJ_TEST_DB_* to point at an existing MySQL. "
            f"Docker said: {detail}"
        )

    tests_dir = Path(__file__).resolve().parents[1]
    compose_file = tests_dir / "docker-compose.yml"
    port = settings.free_port()
    project = f"ioj-tests-{os.getpid()}-{secrets.token_hex(3)}"
    env = os.environ.copy()
    env.update(
        {
            "IOJ_TEST_MYSQL_PORT": str(port),
            "IOJ_TEST_MYSQL_IMAGE": settings.MYSQL_IMAGE,
            "IOJ_TEST_MYSQL_ROOT_PASSWORD": settings.MYSQL_ROOT_PASSWORD,
        }
    )
    _compose_up(project, compose_file, env)

    server = MySqlServer(
        host="127.0.0.1",
        port=port,
        user="root",
        password=settings.MYSQL_ROOT_PASSWORD,
        root_password=settings.MYSQL_ROOT_PASSWORD,
        managed=True,
        project=project,
        compose_file=compose_file,
    )

    deadline = time.monotonic() + 60
    last_error: BaseException | None = None
    while time.monotonic() < deadline:
        try:
            server.version()
            return server
        except BaseException as exc:  # noqa: BLE001 - retry connection errors
            last_error = exc
            time.sleep(0.5)
    server.stop()
    raise DockerUnavailable(f"MySQL container did not become ready: {last_error}")
