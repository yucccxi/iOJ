from __future__ import annotations

import os
import secrets
import socket
import time
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo


TESTS_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = TESTS_DIR.parent

SCHEMA_SQL = REPO_ROOT / "server" / "src" / "main" / "resources" / "db" / "schema.sql"
SEED_SQL = REPO_ROOT / "server" / "src" / "main" / "resources" / "db" / "seed.sql"
OPENAPI_JSON = REPO_ROOT / "openapi" / "ioj-api-v1.json"

SERVER_TARGET = REPO_ROOT / "server" / "target"
AGENT_TARGET = REPO_ROOT / "judge-agent" / "target"
ARTIFACTS_DIR = TESTS_DIR / ".artifacts"
RUN_ID = time.strftime("%Y%m%d-%H%M%S") + "-" + secrets.token_hex(3)

MYSQL_IMAGE = os.environ.get("IOJ_TEST_MYSQL_IMAGE", "mysql:8.4.13")
MYSQL_ROOT_PASSWORD = os.environ.get("IOJ_TEST_MYSQL_ROOT_PASSWORD", "ioj_test_root")
MYSQL_TEST_PREFIX = "ioj_test_"
_DB_RUN_SUFFIX = RUN_ID.replace("-", "_")


def test_db_name(name: str) -> str:
    """A per-process database name, so two pytest runs cannot clobber each other."""
    return f"{MYSQL_TEST_PREFIX}{_DB_RUN_SUFFIX}_{name}"

PROTOCOL_VERSION = 8

JWT_SECRET = "ioj-test-secret-key-with-at-least-32-bytes"

DEFAULT_PASSWORD = "password123"
ADMIN_USERNAME = "admin"
ADMIN_PASSWORD = "admin123456"


TEST_TIMEZONE = ZoneInfo("Asia/Shanghai")


def now_local() -> datetime:
    """Naive Asia/Shanghai timestamp for MySQL DATETIME columns.

    The server and agent processes run with TZ=Asia/Shanghai. GitHub runners use UTC, so
    test-side timestamps must be converted; otherwise a freshly inserted captcha looks
    eight hours older than the server's clock.
    """
    return datetime.now(TEST_TIMEZONE).replace(tzinfo=None)


def env(name: str, default: str | None = None) -> str | None:
    return os.environ.get(name, default)


def keep_artifacts() -> bool:
    return os.environ.get("IOJ_TEST_KEEP_ARTIFACTS") == "1"


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        return int(sock.getsockname()[1])


def find_jar(target_dir: Path, pattern: str) -> Path:
    candidates = sorted(target_dir.glob(pattern))
    if not candidates:
        raise FileNotFoundError(f"no jar matching {pattern!r} under {target_dir}")
    return max(candidates, key=lambda p: p.stat().st_mtime)


def server_jar() -> Path:
    override = os.environ.get("IOJ_TEST_SERVER_JAR")
    if override:
        return Path(override).expanduser().resolve()
    return find_jar(SERVER_TARGET, "server-*.jar")


def agent_jar() -> Path:
    override = os.environ.get("IOJ_TEST_AGENT_JAR")
    if override:
        return Path(override).expanduser().resolve()
    return find_jar(AGENT_TARGET, "judge-agent-*.jar")


def external_mysql() -> bool:
    return bool(os.environ.get("IOJ_TEST_DB_HOST"))
