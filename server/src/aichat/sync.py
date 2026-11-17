"""持久事件分页与轻量实时唤醒。"""

import asyncio
import json
from contextlib import contextmanager

from aichat.storage import Database


class SyncLog:
    """账号过滤在查询中执行，游标只推进至已交付事件。"""

    def __init__(self, *, database: Database, page_size: int) -> None:
        self.database = database
        self.page_size = page_size

    def latest(self, *, account_id: str) -> int:
        with self.database.connect() as connection:
            return connection.execute(
                'SELECT coalesce(max(seq), 0) FROM events WHERE account_id = ?', (account_id,)
            ).fetchone()[0]

    def read(self, *, account_id: str, after: int) -> dict:
        with self.database.connect() as connection:
            rows = connection.execute(
                'SELECT * FROM events WHERE account_id = ? AND seq > ? ORDER BY seq LIMIT ?',
                (account_id, after, self.page_size + 1),
            ).fetchall()
        selected = rows[: self.page_size]
        return {
            'events': [dict(row) | {'payload': json.loads(s = row['payload'])} for row in selected],
            'cursor': selected[-1]['seq'] if selected else after,
            'has_more': len(rows) > self.page_size,
        }


class LiveSignals:
    """通知只促使客户端补收，事件持久性由 SyncLog 承担。"""

    def __init__(self) -> None:
        self.listeners: dict[str, set[asyncio.Event]] = {}

    @contextmanager
    def subscribe(self, *, account_id: str):
        signal = asyncio.Event()
        listeners = self.listeners.setdefault(account_id, set())
        listeners.add(signal)
        try:
            yield signal
        finally:
            listeners.remove(signal)
            if not listeners:
                del self.listeners[account_id]

    def notify(self, *, account_id: str) -> None:
        for signal in self.listeners.get(account_id, ()):
            signal.set()
