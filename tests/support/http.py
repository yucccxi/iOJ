from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import httpx


@dataclass
class ApiResponse:
    response: httpx.Response

    @property
    def status_code(self) -> int:
        return self.response.status_code

    @property
    def text(self) -> str:
        return self.response.text

    @property
    def content(self) -> bytes:
        return self.response.content

    @property
    def headers(self) -> httpx.Headers:
        return self.response.headers

    @property
    def json(self) -> Any:
        if not self.response.content:
            return None
        try:
            return self.response.json()
        except ValueError:
            return None

    @property
    def code(self) -> int | None:
        body = self.json
        return body.get("code") if isinstance(body, dict) else None

    @property
    def data(self) -> Any:
        body = self.json
        return body.get("data") if isinstance(body, dict) else None

    @property
    def message(self) -> str | None:
        body = self.json
        return body.get("message") if isinstance(body, dict) else None

    def assert_ok(self) -> Any:
        assert self.status_code == 200, self.describe()
        assert self.code == 0, self.describe()
        return self.data

    def assert_error(self, code: int, *, status: int | None = None) -> "ApiResponse":
        if status is not None:
            assert self.status_code == status, self.describe()
        assert self.code == code, self.describe()
        return self

    def describe(self) -> str:
        return (
            f"HTTP {self.status_code} {self.response.request.method} "
            f"{self.response.request.url}\n{self.text[:4000]}"
        )


class ApiClient:
    def __init__(self, base_url: str, *, timeout: float = 30.0) -> None:
        self.base_url = base_url.rstrip("/")
        self._client = httpx.Client(
            base_url=self.base_url,
            timeout=httpx.Timeout(timeout, connect=5.0),
            follow_redirects=False,
        )

    def close(self) -> None:
        self._client.close()

    def request(
        self,
        method: str,
        path: str,
        *,
        token: str | None = None,
        json: Any = None,
        params: dict[str, Any] | None = None,
        data: Any = None,
        content: bytes | None = None,
        files: Any = None,
        headers: dict[str, str] | None = None,
    ) -> ApiResponse:
        request_headers = dict(headers or {})
        if token:
            request_headers["Authorization"] = f"Bearer {token}"
        response = self._client.request(
            method,
            path,
            json=json,
            params=params,
            data=data,
            content=content,
            files=files,
            headers=request_headers,
        )
        return ApiResponse(response)

    def get(self, path: str, **kwargs: Any) -> ApiResponse:
        return self.request("GET", path, **kwargs)

    def post(self, path: str, **kwargs: Any) -> ApiResponse:
        return self.request("POST", path, **kwargs)

    def put(self, path: str, **kwargs: Any) -> ApiResponse:
        return self.request("PUT", path, **kwargs)

    def patch(self, path: str, **kwargs: Any) -> ApiResponse:
        return self.request("PATCH", path, **kwargs)

    def delete(self, path: str, **kwargs: Any) -> ApiResponse:
        return self.request("DELETE", path, **kwargs)

    def __enter__(self) -> "ApiClient":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:  # noqa: ANN001
        self.close()
