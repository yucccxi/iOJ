from __future__ import annotations

import base64
import hashlib
import hmac
import json
import time


def _base64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def make_hs256_token(
    secret: str,
    *,
    user_id: int,
    username: str,
    role: str = "USER",
    token_version: int = 0,
    ttl_seconds: float = 3600,
    now: float | None = None,
    issuer: str = "iOJ",
) -> str:
    """Build a service-compatible HS256 JWT without starting a server."""
    issued_at = time.time() if now is None else now
    header = {"alg": "HS256", "typ": "JWT"}
    payload = {
        "iss": issuer,
        "sub": str(user_id),
        "username": username,
        "role": role,
        "tv": token_version,
        "iat": int(issued_at),
        "exp": int(issued_at + ttl_seconds),
    }
    encoded_header = _base64url(
        json.dumps(header, separators=(",", ":")).encode("utf-8")
    )
    encoded_payload = _base64url(
        json.dumps(payload, separators=(",", ":")).encode("utf-8")
    )
    signing_input = f"{encoded_header}.{encoded_payload}".encode("ascii")
    signature = hmac.new(
        secret.encode("utf-8"), signing_input, hashlib.sha256
    ).digest()
    return f"{encoded_header}.{encoded_payload}.{_base64url(signature)}"
