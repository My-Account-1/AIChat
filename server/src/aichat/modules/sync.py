"""持久事件分页与轻量实时唤醒。"""

import asyncio
from contextlib import contextmanager
from datetime import datetime, timezone
from uuid import uuid4

from sqlalchemy import func, select
from sqlalchemy.orm import Session

from aichat.storage.database import Database
from aichat.storage.tables import SyncEvent


def emit(*, session: Session, account_id: str, kind: str, entity_id: str, payload: dict) -> None:
    """先保存业务实体，再将完整投影加入同一事务。"""
    session.flush()
    session.add(
        instance = SyncEvent(
            id = str(uuid4()),
            account_id = account_id,
            kind = kind,
            entity_id = entity_id,
            payload = payload,
            created_at = datetime.now(tz = timezone.utc).isoformat(),
        )
    )


class SyncLog:
    """账号过滤在查询中执行，游标只推进至已交付事件。"""

    def __init__(self, *, database: Database, page_size: int) -> None:
        self.database = database
        self.page_size = page_size

    def latest(self, *, account_id: str) -> int:
        with self.database.session() as session:
            return session.scalar(
                statement = select(func.coalesce(func.max(SyncEvent.seq), 0)).where(
                    SyncEvent.account_id == account_id
                )
            )

    def read(self, *, account_id: str, after: int) -> dict:
        with self.database.session() as session:
            rows = list(
                session.scalars(
                    statement = select(SyncEvent)
                    .where(SyncEvent.account_id == account_id, SyncEvent.seq > after)
                    .order_by(SyncEvent.seq)
                    .limit(self.page_size + 1)
                )
            )
            selected = rows[: self.page_size]
            return {
                'events': self._payloads(selected),
                'cursor': selected[-1].seq if selected else after,
                'has_more': len(rows) > self.page_size,
            }

    def snapshot(self, *, account_id: str) -> dict:
        """当前资料和增量游标共享一个读取事务，历史正文单独分页。"""
        with self.database.session() as session:
            account = SyncEvent.account_id == account_id
            cursor = session.scalar(statement = select(func.coalesce(func.max(SyncEvent.seq), 0)).where(account))
            family = func.substr(SyncEvent.kind, 1, func.instr(SyncEvent.kind, '.') - 1)
            latest = select(func.max(SyncEvent.seq)).where(
                account, SyncEvent.kind != 'message.upsert',
            ).group_by(family, SyncEvent.entity_id)
            rows = session.scalars(statement = select(SyncEvent).where(SyncEvent.seq.in_(latest)).order_by(SyncEvent.seq))
            return {'events': self._payloads(rows), 'cursor': cursor, 'has_more': False}

    @staticmethod
    def _payloads(rows) -> list[dict]:
        fields = ('seq', 'id', 'account_id', 'kind', 'entity_id', 'payload', 'created_at')
        return [{key: getattr(row, key) for key in fields} for row in rows]


class LiveSignals:
    """通知促使客户端补收；输入提示只保存当前状态。"""

    def __init__(self) -> None:
        self.listeners: dict[str, set[asyncio.Event]] = {}
        self.typing: dict[str, set[str]] = {}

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

    def set_typing(self, *, account_id: str, conversation_id: str, active: bool) -> None:
        conversations = self.typing.setdefault(account_id, set())
        if active:
            conversations.add(conversation_id)
        else:
            conversations.discard(conversation_id)
        if not conversations:
            self.typing.pop(account_id, None)
        self.notify(account_id = account_id)
