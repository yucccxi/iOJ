from __future__ import annotations

from pathlib import Path

import pymysql

from . import settings
from .docker_mysql import MySqlServer


class Database:
    """One isolated test database plus helpers shared by API and judge tests."""

    def __init__(
        self,
        server: MySqlServer,
        name: str,
        *,
        create: bool = True,
        initialize: bool = True,
    ) -> None:
        if not name.startswith(settings.MYSQL_TEST_PREFIX):
            raise ValueError(f"test database name must start with {settings.MYSQL_TEST_PREFIX!r}")
        self.server = server
        self.name = name
        if create:
            self.server.create_database(name)
        self.conn = server.connect(name)
        if initialize:
            self.apply_file(settings.SCHEMA_SQL)
            self.apply_file(settings.SEED_SQL)

    def close(self) -> None:
        self.conn.close()

    def apply_file(self, path: Path) -> None:
        sql = path.read_text(encoding="utf-8")
        with self.conn.cursor() as cur:
            cur.execute(sql)
            while cur.nextset():
                pass

    def execute(self, sql: str, params: tuple | list | None = None) -> int:
        with self.conn.cursor() as cur:
            cur.execute(sql, params)
            return cur.rowcount

    def executemany(self, sql: str, rows: list[tuple]) -> int:
        with self.conn.cursor() as cur:
            cur.executemany(sql, rows)
            return cur.rowcount

    def query(self, sql: str, params: tuple | list | None = None) -> list[dict]:
        with self.conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(sql, params)
            return list(cur.fetchall())

    def query_one(self, sql: str, params: tuple | list | None = None) -> dict | None:
        rows = self.query(sql, params)
        return rows[0] if rows else None

    def scalar(self, sql: str, params: tuple | list | None = None):
        row = self.query_one(sql, params)
        if row is None:
            return None
        return next(iter(row.values()))

    def reset(self) -> None:
        tables = self.query(
            """
            SELECT table_name AS name
            FROM information_schema.tables
            WHERE table_schema = %s AND table_type = 'BASE TABLE'
            """,
            (self.name,),
        )
        self.execute("SET FOREIGN_KEY_CHECKS = 0")
        try:
            for row in tables:
                self.execute(f"TRUNCATE TABLE `{row['name']}`")
        finally:
            self.execute("SET FOREIGN_KEY_CHECKS = 1")
        self.apply_file(settings.SEED_SQL)

    def drop(self) -> None:
        self.close()
        self.server.drop_database(self.name)
