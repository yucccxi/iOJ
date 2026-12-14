from __future__ import annotations

import json
import time
from typing import Any

from websockets.sync.client import ClientConnection, connect

from . import settings
from .server import Server


class JudgeWs:
    """Small synchronous client for the internal judge WebSocket."""

    def __init__(
        self,
        server: Server,
        key: str,
        node_id: str,
        *,
        languages: list[str] | None = None,
        max_concurrency: int = 1,
    ) -> None:
        self.server = server
        self.key = key
        self.node_id = node_id
        self.languages = languages or ["JAVA", "CPP", "C", "PYTHON3"]
        self.max_concurrency = max_concurrency
        self.connection: ClientConnection | None = None
        self.hello_ack: dict[str, Any] | None = None

    def __enter__(self) -> "JudgeWs":
        self.connect()
        self.hello()
        self.hello_ack = self.wait_hello_ack()
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    @property
    def url(self) -> str:
        base = self.server.base_url
        if base.startswith("https://"):
            base = "wss://" + base[len("https://") :]
        else:
            base = "ws://" + base[len("http://") :]
        return base.rstrip("/") + "/internal/judge/ws"

    def connect(self, timeout: float = 10.0) -> None:
        self.connection = connect(
            self.url,
            additional_headers={"Authorization": f"Bearer {self.key}"},
            proxy=None,
            open_timeout=timeout,
            ping_interval=None,
            max_size=2 * 1024 * 1024,
            legacy=True,
        )

    def hello(self, protocol_version: int | None = None) -> None:
        self.send(
            "hello",
            {
                "protocolVersion": protocol_version or settings.PROTOCOL_VERSION,
                "nodeId": self.node_id,
                "hostname": "test-host",
                "version": "0.0.1",
                "languages": self.languages,
                "maxConcurrency": self.max_concurrency,
                "isolateVersion": "test",
            },
        )

    def send(self, message_type: str, payload: Any) -> None:
        assert self.connection is not None
        self.connection.send(json.dumps({"type": message_type, "payload": payload}))

    def recv(self, timeout: float = 5.0) -> dict[str, Any]:
        assert self.connection is not None
        raw = self.connection.recv(timeout=timeout)
        return json.loads(raw)

    def recv_until(self, message_type: str, timeout: float = 10.0) -> dict[str, Any]:
        deadline = time.monotonic() + timeout
        while True:
            remaining = max(0.01, deadline - time.monotonic())
            message = self.recv(timeout=remaining)
            if message.get("type") == "ping":
                self.send("pong", {"nonce": (message.get("payload") or {}).get("nonce", 0)})
                continue
            if message.get("type") == message_type:
                return message.get("payload") or {}
            if time.monotonic() >= deadline:
                raise TimeoutError(f"timed out waiting for {message_type}")

    def wait_hello_ack(self, timeout: float = 10.0) -> dict[str, Any]:
        return self.recv_until("hello_ack", timeout)

    def wait_task(self, timeout: float = 10.0) -> dict[str, Any]:
        return self.recv_until("task", timeout)

    def progress(self, task: dict[str, Any], ordinal: int, status: str, *, message: str | None = None) -> None:
        self.send(
            "case_progress",
            {
                "submissionId": task["submissionId"],
                "claimToken": task["claimToken"],
                "ordinal": ordinal,
                "status": status,
                "timeUsedMs": 1,
                "memoryUsedKb": 1024,
                "message": message,
            },
        )

    def heartbeat(self, task: dict[str, Any]) -> None:
        self.send(
            "task_heartbeat",
            {
                "submissionId": task["submissionId"],
                "claimToken": task["claimToken"],
            },
        )

    def pump(self, tasks: list[dict[str, Any]], duration: float, interval: float = 0.2) -> list[dict[str, Any]]:
        """Sends heartbeats for ``tasks`` while draining pings and other server messages."""
        messages: list[dict[str, Any]] = []
        deadline = time.monotonic() + duration
        next_send = time.monotonic()
        while time.monotonic() < deadline:
            now = time.monotonic()
            if now >= next_send:
                for task in tasks:
                    self.heartbeat(task)
                next_send = now + interval
            try:
                message = self.recv(timeout=0.05)
            except TimeoutError:
                continue
            if message.get("type") == "ping":
                self.send("pong", {"nonce": (message.get("payload") or {}).get("nonce", 0)})
            else:
                messages.append(message)
        return messages

    def result(self, task: dict[str, Any], status: str, *, cases: list[dict[str, Any]] | None = None) -> None:
        self.send(
            "task_result",
            {
                "submissionId": task["submissionId"],
                "claimToken": task["claimToken"],
                "status": status,
                "timeUsedMs": 1,
                "memoryUsedKb": 1024,
                "compileMessage": None,
                "judgeMessage": None,
                "cases": cases or [],
            },
        )

    def wait_result_ack(self, timeout: float = 10.0) -> dict[str, Any]:
        return self.recv_until("task_result_ack", timeout)

    def wait_cancelled(self, timeout: float = 10.0) -> dict[str, Any]:
        return self.recv_until("task_cancelled", timeout)

    def release(self, task: dict[str, Any], reason: str = "test release") -> None:
        self.send(
            "task_release",
            {
                "submissionId": task["submissionId"],
                "claimToken": task["claimToken"],
                "reason": reason,
            },
        )

    def close(self) -> None:
        if self.connection is not None:
            self.connection.close()
            self.connection = None


def connect_judge(
    server: Server,
    key: str,
    node_id: str,
    *,
    languages: list[str] | None = None,
    max_concurrency: int = 1,
) -> JudgeWs:
    return JudgeWs(server, key, node_id, languages=languages, max_concurrency=max_concurrency)
