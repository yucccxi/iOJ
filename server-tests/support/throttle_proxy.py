from __future__ import annotations

import asyncio
import threading
from dataclasses import dataclass


@dataclass
class ThrottleProxy:
    """A protocol-agnostic TCP proxy used to slow down large HTTP downloads in e2e tests.

    WebSocket frames, pings and other small messages pass through immediately. Only chunks larger
    than ``chunk_threshold`` are delayed, so the control plane stays responsive while a test case
    ZIP is transferred at ``bytes_per_second``.
    """

    target_host: str
    target_port: int
    bytes_per_second: int
    chunk_threshold: int = 4096

    def __post_init__(self) -> None:
        if self.bytes_per_second <= 0:
            raise ValueError("bytes_per_second must be positive")
        self._loop: asyncio.AbstractEventLoop | None = None
        self._thread: threading.Thread | None = None
        self._server: asyncio.AbstractServer | None = None
        self._port: int | None = None
        self._ready = threading.Event()

    @property
    def port(self) -> int:
        if self._port is None:
            raise RuntimeError("throttle proxy has not started")
        return self._port

    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self.port}"

    def start(self) -> "ThrottleProxy":
        self._thread = threading.Thread(target=self._run, name="throttle-proxy", daemon=True)
        self._thread.start()
        if not self._ready.wait(timeout=5):
            raise RuntimeError("throttle proxy did not start")
        return self

    def stop(self) -> None:
        loop = self._loop
        if loop is not None:
            loop.call_soon_threadsafe(self._stop_loop)
        if self._thread is not None:
            self._thread.join(timeout=5)
            self._thread = None

    def __enter__(self) -> "ThrottleProxy":
        return self.start()

    def __exit__(self, exc_type, exc, tb) -> None:
        self.stop()

    def _run(self) -> None:
        loop = asyncio.new_event_loop()
        self._loop = loop
        asyncio.set_event_loop(loop)
        try:
            loop.run_until_complete(self._start())
            loop.run_forever()
        finally:
            try:
                loop.run_until_complete(loop.shutdown_asyncgens())
            finally:
                loop.close()

    async def _start(self) -> None:
        self._server = await asyncio.start_server(self._handle, "127.0.0.1", 0)
        self._port = self._server.sockets[0].getsockname()[1]
        self._ready.set()

    def _stop_loop(self) -> None:
        if self._server is not None:
            self._server.close()
        assert self._loop is not None
        self._loop.stop()

    async def _handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            target_reader, target_writer = await asyncio.open_connection(
                self.target_host, self.target_port
            )
        except OSError:
            writer.close()
            return
        try:
            await asyncio.gather(
                self._pump(reader, target_writer),
                self._pump(target_reader, writer),
            )
        finally:
            writer.close()
            target_writer.close()

    async def _pump(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            while True:
                data = await reader.read(16 * 1024)
                if not data:
                    break
                writer.write(data)
                await writer.drain()
                if len(data) > self.chunk_threshold:
                    await asyncio.sleep(len(data) / self.bytes_per_second)
        except (ConnectionError, asyncio.IncompleteReadError, OSError):
            pass
        finally:
            try:
                writer.close()
            except Exception:  # noqa: BLE001 - closing a broken pipe is best effort
                pass
