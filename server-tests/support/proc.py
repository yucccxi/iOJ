from __future__ import annotations

import os
import signal
import subprocess
import time
from pathlib import Path
from typing import Callable, TypeVar


T = TypeVar("T")


class WaitTimeout(TimeoutError):
    pass


def wait_until(
    predicate: Callable[[], T | bool],
    *,
    timeout: float,
    interval: float = 0.2,
    description: str = "condition",
) -> T:
    """Poll predicate until it returns truthy; raise WaitTimeout with the last error."""
    deadline = time.monotonic() + timeout
    last_error: BaseException | None = None
    while time.monotonic() < deadline:
        try:
            value = predicate()
            if value:
                return value  # type: ignore[return-value]
        except BaseException as exc:  # noqa: BLE001 - diagnostics are more useful than the type
            last_error = exc
        time.sleep(interval)
    detail = f" ({last_error})" if last_error is not None else ""
    raise WaitTimeout(f"timed out after {timeout:.1f}s waiting for {description}{detail}")


def tail(path: Path, lines: int = 80) -> str:
    try:
        content = path.read_text(encoding="utf-8", errors="replace").splitlines()
    except FileNotFoundError:
        return ""
    return "\n".join(content[-lines:])


def kill_process_tree(process: subprocess.Popen[bytes], sig: int = signal.SIGTERM) -> None:
    if process.poll() is not None:
        return
    try:
        os.killpg(os.getpgid(process.pid), sig)
    except ProcessLookupError:
        return


class ManagedProcess:
    """A subprocess with its own process group and a log file."""

    def __init__(self, command: list[str], *, cwd: Path, log_path: Path, env: dict[str, str]) -> None:
        self.command = command
        self.cwd = cwd
        self.log_path = log_path
        self.env = env
        self.process: subprocess.Popen[bytes] | None = None
        self._log_handle = None

    def start(self) -> None:
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        self._log_handle = self.log_path.open("ab")
        self.process = subprocess.Popen(
            self.command,
            cwd=self.cwd,
            env=self.env,
            stdout=self._log_handle,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )

    @property
    def pid(self) -> int | None:
        return self.process.pid if self.process is not None else None

    def poll(self) -> int | None:
        return self.process.poll() if self.process is not None else None

    def stop(self, timeout: float = 25.0) -> None:
        if self.process is None:
            return
        if self.process.poll() is None:
            kill_process_tree(self.process)
            try:
                self.process.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                kill_process_tree(self.process, signal.SIGKILL)
                self.process.wait(timeout=5)
        if self._log_handle is not None:
            self._log_handle.close()
            self._log_handle = None

    def log_tail(self, lines: int = 80) -> str:
        return tail(self.log_path, lines)
