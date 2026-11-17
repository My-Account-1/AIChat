"""SQLite 连接与随数据保存的服务器身份。"""

import sqlite3
from contextlib import contextmanager
from pathlib import Path
from uuid import uuid4


class Database:
    """每次操作独立连接，业务写入与事件共用同一事务。"""

    def __init__(self, *, directory: Path) -> None:
        directory.mkdir(parents = True, exist_ok = True)
        self.path = directory / 'aichat.db'
        with self.connect() as connection:
            connection.execute('PRAGMA journal_mode = WAL')
            connection.executescript('''
                CREATE TABLE IF NOT EXISTS metadata (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS accounts (
                    id TEXT PRIMARY KEY,
                    username TEXT NOT NULL UNIQUE,
                    password_hash TEXT NOT NULL,
                    nickname TEXT NOT NULL,
                    avatar TEXT,
                    timezone TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    login_failures INTEGER NOT NULL DEFAULT 0,
                    locked_until REAL NOT NULL DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS sessions (
                    token_hash TEXT PRIMARY KEY,
                    account_id TEXT NOT NULL REFERENCES accounts(id),
                    device_id TEXT NOT NULL,
                    expires_at REAL NOT NULL,
                    UNIQUE(account_id, device_id)
                );
                CREATE TABLE IF NOT EXISTS events (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    id TEXT NOT NULL UNIQUE,
                    account_id TEXT NOT NULL REFERENCES accounts(id),
                    kind TEXT NOT NULL,
                    entity_id TEXT NOT NULL,
                    payload TEXT NOT NULL,
                    created_at TEXT NOT NULL
                );
                CREATE INDEX IF NOT EXISTS events_account_seq ON events(account_id, seq);
            ''')
            connection.execute(
                'INSERT OR IGNORE INTO metadata VALUES (?, ?)',
                ('server_id', str(uuid4())),
            )
            self.server_id = connection.execute(
                "SELECT value FROM metadata WHERE key = 'server_id'"
            ).fetchone()['value']

    @contextmanager
    def connect(self):
        """提交完整事务后释放连接，异常时回滚。"""
        connection = sqlite3.connect(database = self.path, timeout = 10)
        connection.row_factory = sqlite3.Row
        connection.execute('PRAGMA foreign_keys = ON')
        try:
            with connection:
                yield connection
        finally:
            connection.close()
