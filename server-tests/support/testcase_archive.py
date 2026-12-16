from __future__ import annotations

import io
import json
import zipfile
from typing import Any, Iterable

from .http import ApiResponse
from .server import Server


def build_archive(
    entries: Iterable[tuple[str, bytes | str]],
    *,
    compression: int = zipfile.ZIP_DEFLATED,
    comment: bytes | None = None,
) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", compression=compression) as archive:
        for name, content in entries:
            archive.writestr(name, content)
        if comment is not None:
            archive.comment = comment
    return buffer.getvalue()


def make_testcases_archive(
    cases: Iterable[dict[str, Any]],
    *,
    raw_json: str | bytes | None = None,
    compression: int = zipfile.ZIP_DEFLATED,
) -> bytes:
    if raw_json is None:
        raw = json.dumps(list(cases), ensure_ascii=False, separators=(",", ":"))
    elif isinstance(raw_json, bytes):
        raw = raw_json
    else:
        raw = raw_json
    return build_archive([("testcases.json", raw)], compression=compression)


def archive_path(problem_id: int) -> str:
    return f"/api/v1/problems/{problem_id}/testcases/archive"


def upload_archive(
    server: Server,
    token: str | None,
    method: str,
    problem_id: int,
    payload: bytes,
    *,
    filename: str = "testcases.zip",
    content_type: str = "application/zip",
) -> ApiResponse:
    return server.api().request(
        method,
        archive_path(problem_id),
        token=token,
        files={"file": (filename, payload, content_type)},
    )
