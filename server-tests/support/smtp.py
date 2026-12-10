from __future__ import annotations

import email
import re
import threading
import time
from dataclasses import dataclass
from email.header import decode_header, make_header
from email.message import Message

from aiosmtpd.controller import Controller

from .settings import free_port


@dataclass(frozen=True)
class CapturedMail:
    sender: str
    recipients: tuple[str, ...]
    raw: bytes

    @property
    def message(self) -> Message:
        return email.message_from_bytes(self.raw)

    @property
    def subject(self) -> str:
        raw = str(self.message.get("Subject", ""))
        return str(make_header(decode_header(raw)))

    def body(self) -> str:
        msg = self.message
        if msg.is_multipart():
            parts: list[str] = []
            for part in msg.walk():
                if part.get_content_type() == "text/plain":
                    payload = part.get_payload(decode=True) or b""
                    parts.append(payload.decode(part.get_content_charset() or "utf-8", "replace"))
            return "\n".join(parts)
        payload = msg.get_payload(decode=True)
        if payload is None:
            return str(msg.get_payload())
        return payload.decode(msg.get_content_charset() or "utf-8", "replace")


class _Handler:
    def __init__(self, owner: "FakeSmtp") -> None:
        self.owner = owner

    async def handle_DATA(self, server, session, envelope):  # noqa: ANN001 - aiosmtpd protocol
        self.owner._append(  # noqa: SLF001 - small internal protocol
            CapturedMail(
                sender=envelope.mail_from or "",
                recipients=tuple(envelope.rcpt_tos),
                raw=envelope.original_content or b"",
            )
        )
        return "250 Message accepted for delivery"


class FakeSmtp:
    """In-process SMTP sink used by email-code tests; no external service is required."""

    def __init__(self, host: str = "127.0.0.1") -> None:
        self.host = host
        self._controller: Controller | None = None
        self._port: int | None = None
        self._messages: list[CapturedMail] = []
        self._lock = threading.Lock()

    def _append(self, mail: CapturedMail) -> None:
        with self._lock:
            self._messages.append(mail)

    def start(self) -> "FakeSmtp":
        self._port = free_port()
        self._controller = Controller(_Handler(self), hostname=self.host, port=self._port)
        self._controller.start()
        return self

    @property
    def port(self) -> int:
        assert self._port is not None
        return self._port

    def stop(self) -> None:
        if self._controller is not None:
            self._controller.stop()
            self._controller = None

    @property
    def messages(self) -> list[CapturedMail]:
        with self._lock:
            return list(self._messages)

    def clear(self) -> None:
        with self._lock:
            self._messages.clear()

    def for_recipient(self, recipient: str) -> list[CapturedMail]:
        return [m for m in self.messages if recipient in m.recipients]

    def wait_for_mail(self, recipient: str, *, timeout: float = 10.0) -> CapturedMail:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            found = self.for_recipient(recipient)
            if found:
                return found[-1]
            time.sleep(0.05)
        raise TimeoutError(f"no SMTP mail for {recipient!r} after {timeout:.1f}s")

    def wait_for_code(self, recipient: str, *, timeout: float = 10.0) -> str:
        mail = self.wait_for_mail(recipient, timeout=timeout)
        match = re.search(r"(?<!\d)(\d{6})(?!\d)", mail.body())
        if not match:
            raise AssertionError(f"no 6-digit code in mail to {recipient}: {mail.body()!r}")
        return match.group(1)

    def __enter__(self) -> "FakeSmtp":
        return self.start()

    def __exit__(self, exc_type, exc, tb) -> None:  # noqa: ANN001
        self.stop()
