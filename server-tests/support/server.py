from __future__ import annotations

import copy
import os
import shutil
import subprocess
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import httpx
import yaml

from . import settings
from .database import Database
from .docker_mysql import MySqlServer
from .http import ApiClient
from .proc import ManagedProcess


def _deep_merge(base: dict[str, Any], extra: dict[str, Any]) -> dict[str, Any]:
    result = copy.deepcopy(base)
    for key, value in extra.items():
        if isinstance(value, dict) and isinstance(result.get(key), dict):
            result[key] = _deep_merge(result[key], value)
        else:
            result[key] = copy.deepcopy(value)
    return result


def ensure_jars(*, force: bool = False) -> None:
    need_build = force or os.environ.get("IOJ_TEST_REBUILD") == "1"
    if not need_build:
        try:
            settings.server_jar()
            settings.agent_jar()
        except FileNotFoundError:
            need_build = True
    if not need_build:
        return
    subprocess.run(
        ["./mvnw", "-q", "-Dmaven.test.skip=true", "package"],
        cwd=settings.REPO_ROOT,
        check=True,
        timeout=900,
    )


@dataclass
class ServerOptions:
    name: str
    db_name: str
    captcha: bool = False
    email: bool = False
    openapi: bool = False
    smtp_host: str = "127.0.0.1"
    smtp_port: int | None = None
    auto_publish: bool = True
    initial_lease_ms: int = 20_000
    lease_scan_interval_ms: int = 1_000
    progress_lease_extra_ms: int = 10_000
    progress_lease_multiplier: float = 2.0
    task_heartbeat_interval_ms: int = 5_000
    task_heartbeat_lease_ms: int = 30_000
    setup_max_ms: int = 600_000
    completed_progress_retention_ms: int = 60_000
    progress_cleanup_interval_ms: int = 10_000
    max_attempts: int = 3
    node_offline_seconds: int = 90
    jwt_expiration: str = "7d"
    jwt_secret: str = settings.JWT_SECRET
    max_testcase_bytes: int | None = None
    max_testcase_archive_bytes: int | None = None
    max_testcase_json_bytes: int | None = None
    max_testcase_import_concurrency: int | None = None
    max_code_length: int | None = None
    max_testcases: int | None = None
    extra_yaml: dict[str, Any] = field(default_factory=dict)
    extra_env: dict[str, str] = field(default_factory=dict)


class Server:
    def __init__(self, mysql: MySqlServer, options: ServerOptions, run_dir: Path) -> None:
        self.mysql = mysql
        self.options = options
        self.run_dir = run_dir / options.name
        self.run_dir.mkdir(parents=True, exist_ok=True)
        self.port = settings.free_port()
        self.base_url = f"http://127.0.0.1:{self.port}"
        self.db: Database | None = None
        self.process: ManagedProcess | None = None
        self._api: ApiClient | None = None
        self._admin_token: str | None = None

    @property
    def config_path(self) -> Path:
        return self.run_dir / "server.yaml"

    @property
    def log_path(self) -> Path:
        return self.run_dir / "server.log"

    def _datasource_url(self) -> str:
        return (
            f"jdbc:mysql://{self.mysql.host}:{self.mysql.port}/{self.options.db_name}"
            "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
            "&allowPublicKeyRetrieval=true&useSSL=false&rewriteBatchedStatements=true"
        )

    def _yaml(self) -> dict[str, Any]:
        options = self.options
        config: dict[str, Any] = {
            "server": {"port": self.port},
            "spring": {
                "main": {"banner-mode": "off"},
                "datasource": {
                    "url": self._datasource_url(),
                    "username": self.mysql.user,
                    "password": self.mysql.password,
                    "driver-class-name": "com.mysql.cj.jdbc.Driver",
                    "hikari": {"maximum-pool-size": 10},
                },
                "mail": {
                    "host": options.smtp_host,
                    "port": options.smtp_port or 25,
                    "properties": {
                        "mail": {
                            "smtp": {
                                "auth": False,
                                "starttls": {"enable": False},
                                "connectiontimeout": 5_000,
                                "timeout": 5_000,
                                "writetimeout": 5_000,
                            }
                        }
                    },
                },
                "lifecycle": {"timeout-per-shutdown-phase": "20s"},
                "task": {"scheduling": {"pool": {"size": 4}}},
            },
            "springdoc": {"api-docs": {"enabled": options.openapi}},
            "ioj": {
                "jwt": {
                    "secret": options.jwt_secret,
                    "expiration": options.jwt_expiration,
                },
                "testcase": {"root": str(self.run_dir / "testcases")},
                "problem": {"auto-publish": options.auto_publish},
                "submission": {
                    "rate-limit": {"enabled": False},
                },
                "captcha": {
                    "enabled": options.captcha,
                    "ttl-seconds": 120,
                    "max-attempts": 3,
                    "code-length": 5,
                    "rate-limit": {"enabled": False},
                },
                "email-code": {
                    "enabled": options.email,
                    "from": "no-reply@localhost",
                },
                "judge": {
                    "dispatch": {
                        "initial-lease-ms": options.initial_lease_ms,
                        "lease-scan-interval-ms": options.lease_scan_interval_ms,
                        "progress-lease-extra-ms": options.progress_lease_extra_ms,
                        "progress-lease-multiplier": options.progress_lease_multiplier,
                        "task-heartbeat-interval-ms": options.task_heartbeat_interval_ms,
                        "task-heartbeat-lease-ms": options.task_heartbeat_lease_ms,
                        "setup-max-ms": options.setup_max_ms,
                        "completed-progress-retention-ms": options.completed_progress_retention_ms,
                        "progress-cleanup-interval-ms": options.progress_cleanup_interval_ms,
                        "max-attempts": options.max_attempts,
                        "node-offline-seconds": options.node_offline_seconds,
                    },
                    "checker": {"probe-commands": ["g++ --version"]},
                    "interactor": {"probe-commands": ["g++ --version"]},
                },
            },
            "logging": {
                "level": {
                    "root": "warn",
                    "me.iynotuo.judge": "info",
                }
            },
        }
        if options.max_testcase_bytes is not None:
            config["ioj"]["problem"]["max-testcase-bytes"] = options.max_testcase_bytes
        if options.max_testcase_archive_bytes is not None:
            config["ioj"]["problem"]["max-testcase-archive-bytes"] = options.max_testcase_archive_bytes
        if options.max_testcase_json_bytes is not None:
            config["ioj"]["problem"]["max-testcase-json-bytes"] = options.max_testcase_json_bytes
        if options.max_testcase_import_concurrency is not None:
            config["ioj"]["problem"]["max-testcase-import-concurrency"] = (
                options.max_testcase_import_concurrency
            )
        if options.max_testcases is not None:
            config["ioj"]["problem"]["max-testcases"] = options.max_testcases
        if options.max_code_length is not None:
            config["ioj"]["submission"]["max-code-length"] = options.max_code_length
        return _deep_merge(config, options.extra_yaml)

    def start(self, *, reuse_database: bool = False) -> "Server":
        ensure_jars()
        if self.db is None:
            self.db = Database(
                self.mysql,
                self.options.db_name,
                create=not reuse_database,
                initialize=not reuse_database,
            )
        self.config_path.write_text(
            yaml.safe_dump(self._yaml(), allow_unicode=True, sort_keys=False),
            encoding="utf-8",
        )
        env = os.environ.copy()
        env.update(
            {
                "TZ": "Asia/Shanghai",
                "JAVA_TOOL_OPTIONS": "",
            }
        )
        env.update(self.options.extra_env)
        command = [
            _java_binary(),
            "-jar",
            str(settings.server_jar()),
            f"--server.port={self.port}",
            f"--spring.config.additional-location=file:{self.config_path}",
        ]
        self.process = ManagedProcess(command, cwd=settings.REPO_ROOT, log_path=self.log_path, env=env)
        self.process.start()
        try:
            self.wait_ready()
        except BaseException:
            self.process.stop(timeout=10)
            raise
        return self

    def wait_ready(self, timeout: float = 90.0) -> None:
        assert self.process is not None
        deadline = time.monotonic() + timeout
        last_error: BaseException | None = None
        while time.monotonic() < deadline:
            exit_code = self.process.poll()
            if exit_code is not None:
                raise RuntimeError(
                    f"server {self.options.name} exited with {exit_code}\n{self.log_tail()}"
                )
            try:
                response = httpx.get(f"{self.base_url}/api/v1/meta/languages", timeout=2.0)
                if response.status_code == 200:
                    return
            except BaseException as exc:  # noqa: BLE001 - connection errors are expected while booting
                last_error = exc
            time.sleep(0.2)
        detail = f" ({last_error})" if last_error is not None else ""
        raise TimeoutError(
            f"timed out after {timeout:.1f}s waiting for server {self.options.name}{detail}\n"
            f"{self.log_tail()}"
        )

    def api(self) -> ApiClient:
        if self._api is None:
            self._api = ApiClient(self.base_url)
        return self._api

    def login_admin(self) -> str:
        if self._admin_token is not None:
            return self._admin_token
        api = self.api()
        body: dict[str, Any] = {
            "account": settings.ADMIN_USERNAME,
            "password": settings.ADMIN_PASSWORD,
        }
        if self.options.captcha:
            from .captcha import insert_captcha

            assert self.db is not None
            body["captchaId"] = insert_captcha(self.db, purpose="LOGIN")
            body["captchaCode"] = "ABCDE"
        response = api.post("/api/v1/auth/login", json=body)
        if response.status_code == 200 and response.code == 0:
            self._admin_token = response.data["token"]
            return self._admin_token
        # Some tests start from a database that removed the seed admin; create one on demand.
        assert self.db is not None
        username = "admin" + os.urandom(3).hex()
        email = f"{username}@example.com"
        created = api.post(
            "/api/v1/auth/register",
            json={
                "username": username,
                "email": email,
                "password": settings.DEFAULT_PASSWORD,
            },
        )
        assert created.status_code == 200, created.describe()
        self.db.execute("UPDATE users SET role = 'ADMIN' WHERE username = %s", (username,))
        logged_in = api.post(
            "/api/v1/auth/login",
            json={"account": username, "password": settings.DEFAULT_PASSWORD},
        )
        self._admin_token = logged_in.assert_ok()["token"]
        return self._admin_token

    def create_judge_key(self, name: str = "judge-test") -> str:
        data = self.api().post(
            "/api/v1/admin/judge-keys",
            token=self.login_admin(),
            json={"name": name},
        ).assert_ok()
        return str(data["key"])

    def stop(self) -> None:
        if self.process is not None:
            self.process.stop()
            self.process = None
        if self._api is not None:
            self._api.close()
            self._api = None

    def close(self) -> None:
        self.stop()
        if self.db is not None:
            self.db.drop()
            self.db = None

    def log_tail(self, lines: int = 100) -> str:
        if self.process is not None:
            return self.process.log_tail(lines)
        try:
            return "\n".join(self.log_path.read_text(encoding="utf-8", errors="replace").splitlines()[-lines:])
        except FileNotFoundError:
            return ""

    def __enter__(self) -> "Server":
        return self.start()

    def __exit__(self, exc_type, exc, tb) -> None:  # noqa: ANN001
        self.close()


def _java_binary() -> str:
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / "java"
        if candidate.exists():
            return str(candidate)
    java = shutil.which("java")
    if not java:
        raise RuntimeError("java executable not found; install JDK 21 or set JAVA_HOME")
    return java
