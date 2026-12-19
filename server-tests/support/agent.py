from __future__ import annotations

import os
import shutil
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import yaml

from . import settings
from .factories import wait_node_online
from .proc import ManagedProcess
from .server import Server, _java_binary, ensure_jars


def _agent_path_entries() -> list[str]:
    entries: list[str] = []
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        entries.append(str(Path(java_home) / "bin"))
    entries.extend(["/usr/local/bin", "/usr/bin", "/bin"])
    return [entry for entry in entries if Path(entry).is_dir()]


def _java_extra_dirs() -> list[str]:
    candidates: list[str] = []
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidates.append(java_home)
    for path in ("/etc/java-21-openjdk", "/etc/java-17-openjdk"):
        if Path(path).exists():
            candidates.append(path)
    # Deduplicate while preserving order.
    result: list[str] = []
    for item in candidates:
        if item not in result:
            result.append(item)
    return result


@dataclass
class AgentOptions:
    name: str = "judge-agent"
    node_id: str | None = None
    concurrency: int = 1
    isolate_binary: str | None = None
    box_id_start: int | None = None
    box_id_count: int | None = None
    cache_dir: Path | None = None
    server_url: str | None = None
    extra_yaml: dict[str, Any] = field(default_factory=dict)
    extra_env: dict[str, str] = field(default_factory=dict)


class Agent:
    def __init__(
        self,
        server: Server,
        run_dir: Path,
        *,
        key: str | None = None,
        options: AgentOptions | None = None,
    ) -> None:
        self.server = server
        self.options = options or AgentOptions()
        self.node_id = self.options.node_id or f"node-{os.urandom(3).hex()}"
        self.key = key or server.create_judge_key(self.node_id)
        self.run_dir = run_dir / self.options.name
        self.run_dir.mkdir(parents=True, exist_ok=True)
        self.cache_dir = self.options.cache_dir or (self.run_dir / "cache")
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        self.process: ManagedProcess | None = None

    @property
    def config_path(self) -> Path:
        return self.run_dir / "agent.yaml"

    @property
    def log_path(self) -> Path:
        return self.run_dir / "agent.log"

    def _yaml(self) -> dict[str, Any]:
        isolate_binary = (
            self.options.isolate_binary
            or os.environ.get("IOJ_TEST_ISOLATE_BINARY")
            or "/usr/bin/isolate"
        )
        isolate_config: dict[str, Any] = {
            "binary": isolate_binary,
            "check-on-startup": True,
            "extra-dirs": _java_extra_dirs(),
        }
        if self.options.box_id_start is not None:
            isolate_config["box-id-start"] = self.options.box_id_start
        if self.options.box_id_count is not None:
            isolate_config["box-id-count"] = self.options.box_id_count
        config: dict[str, Any] = {
            "spring": {"main": {"banner-mode": "off"}},
            "ioj": {
                "agent": {
                    "server-url": self.options.server_url or self.server.base_url,
                    "key": self.key,
                    "node-id": self.node_id,
                    "concurrency": self.options.concurrency,
                    "ws-connect-timeout-seconds": 10,
                    "ws-reconnect-min-ms": 100,
                    "ws-reconnect-max-ms": 1000,
                    "result-ack-timeout-seconds": 5,
                    "request-timeout-seconds": 15,
                    "probe-timeout-ms": 5000,
                    "testcase-cache": {
                        "enabled": True,
                        "directory": str(self.cache_dir),
                    },
                },
                "judge": {
                    "isolate": isolate_config,
                    "checker": {},
                    "interactor": {},
                },
            },
            "logging": {
                "level": {
                    "root": "warn",
                    "me.iynotuo.judge": "info",
                }
            },
        }
        return _merge(config, self.options.extra_yaml)

    def start(self, *, wait_online: bool = True, timeout: float = 45.0) -> "Agent":
        ensure_jars()
        self.config_path.write_text(
            yaml.safe_dump(self._yaml(), allow_unicode=True, sort_keys=False),
            encoding="utf-8",
        )
        env = os.environ.copy()
        env.update({"TZ": "Asia/Shanghai"})
        # The test process may have uv/setup-python directories first on PATH. Those paths are
        # outside /usr and are not mounted into Isolate, so the agent must resolve interpreters
        # from the host's system directories (plus JAVA_HOME when setup-java is used).
        env["PATH"] = os.environ.get(
            "IOJ_TEST_AGENT_PATH",
            os.pathsep.join(_agent_path_entries()),
        )
        env.update(self.options.extra_env)
        command = [
            _java_binary(),
            "-jar",
            str(settings.agent_jar()),
            f"--spring.config.additional-location=file:{self.config_path}",
        ]
        self.process = ManagedProcess(command, cwd=settings.REPO_ROOT, log_path=self.log_path, env=env)
        self.process.start()
        if wait_online:
            try:
                self.wait_online(timeout=timeout)
            except BaseException:
                self.stop()
                raise
        return self

    def wait_online(self, timeout: float = 45.0) -> dict[str, Any]:
        assert self.process is not None
        deadline = time.monotonic() + timeout
        last_error: BaseException | None = None
        while time.monotonic() < deadline:
            exit_code = self.process.poll()
            if exit_code is not None:
                raise RuntimeError(
                    f"judge agent {self.node_id} exited with {exit_code}\n{self.log_tail()}"
                )
            try:
                return wait_node_online(self.server, self.node_id, timeout=1.0)
            except BaseException as exc:  # noqa: BLE001 - node may not be registered yet
                last_error = exc
            time.sleep(0.2)
        detail = f" ({last_error})" if last_error is not None else ""
        raise TimeoutError(
            f"timed out after {timeout:.1f}s waiting for agent {self.node_id}{detail}\n"
            f"{self.log_tail()}"
        )

    def stop(self) -> None:
        if self.process is not None:
            self.process.stop()
            self.process = None

    def log_tail(self, lines: int = 100) -> str:
        if self.process is not None:
            return self.process.log_tail(lines)
        try:
            return "\n".join(self.log_path.read_text(encoding="utf-8", errors="replace").splitlines()[-lines:])
        except FileNotFoundError:
            return ""

    def wait_exit(self, timeout: float = 30.0) -> int:
        assert self.process is not None
        try:
            return self.process.process.wait(timeout=timeout)  # type: ignore[union-attr]
        except Exception as exc:  # noqa: BLE001
            raise TimeoutError(f"agent did not exit within {timeout}s\n{self.log_tail()}") from exc

    def __enter__(self) -> "Agent":
        return self.start()

    def __exit__(self, exc_type, exc, tb) -> None:  # noqa: ANN001
        self.stop()


def _merge(base: dict[str, Any], extra: dict[str, Any]) -> dict[str, Any]:
    result = dict(base)
    for key, value in extra.items():
        if isinstance(value, dict) and isinstance(result.get(key), dict):
            result[key] = _merge(result[key], value)
        else:
            result[key] = value
    return result


def isolate_available() -> bool:
    binary = os.environ.get("IOJ_TEST_ISOLATE_BINARY", "/usr/bin/isolate")
    return Path(binary).exists() and os.access(binary, os.X_OK)


def compilers_available() -> dict[str, str | None]:
    return {name: shutil.which(name) for name in ("g++", "gcc", "javac", "java", "python3")}
