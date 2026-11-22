"""持久事件分页与轻量实时唤醒。"""

import asyncio
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from uuid import uuid4

from sqlalchemy import delete, func, select, tuple_
from sqlalchemy.dialects.sqlite import insert
from sqlalchemy.orm import Session

from aichat.contract import SyncKind
from aichat.storage.database import Database
from aichat.storage.tables import Conversation, ConversationKind, Message, SyncEvent, SyncFloor, SyncProjection


CURRENT_FAMILIES = frozenset({'conversation', 'contact', 'shared_group', 'moment'})


def emit(*, session: Session, account_id: str, kind: str, entity_id: str, payload: dict) -> None:
    """业务实体、轻量收件事件和当前投影共用一次事务。"""
    kind = SyncKind(kind).value
    family = kind.partition('.')[0]
    event = SyncEvent(
        id = str(uuid4()),
        account_id = account_id,
        kind = kind,
        entity_id = entity_id,
        payload = {} if family in CURRENT_FAMILIES or family == 'message' else payload,
        created_at = datetime.now(tz = timezone.utc).isoformat(),
    )
    session.add(instance = event)
    session.info.setdefault('sync_recipients', set()).add(account_id)
    if family == 'message':
        return
    session.flush()
    projection = {
        'seq': event.seq, 'id': event.id, 'kind': kind, 'payload': payload, 'created_at': event.created_at,
    }
    session.execute(statement = insert(SyncProjection).values(
        account_id = account_id, family = family, entity_id = entity_id, **projection,
    ).on_conflict_do_update(
        index_elements = ('account_id', 'family', 'entity_id'), set_ = projection,
    ))


class SyncLog:
    """按账号读取当前投影，游标记录已扫描的位置。"""

    def __init__(self, *, database: Database, page_size: int, retention_days: int) -> None:
        self.database = database
        self.page_size = page_size
        self.retention = timedelta(days = retention_days)

    def _floor(self, *, session: Session, account_id: str) -> int:
        record = session.get(entity = SyncFloor, ident = account_id)
        return record.seq if record is not None else 0

    def _latest(self, *, session: Session, account_id: str) -> int:
        retained = session.scalar(statement = select(func.max(SyncEvent.seq)).where(
            SyncEvent.account_id == account_id,
        ))
        return max(retained or 0, self._floor(session = session, account_id = account_id))

    def latest(self, *, account_id: str) -> int:
        with self.database.session() as session:
            return self._latest(session = session, account_id = account_id)

    def read(self, *, account_id: str, after: int) -> dict:
        with self.database.session() as session:
            if after < self._floor(session = session, account_id = account_id):
                from aichat.modules.accounts import AccountError

                raise AccountError(message = '需要重建同步副本', status = 409, code = 'snapshot_required')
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
                'events': self._page(session = session, account_id = account_id, selected = selected),
                'cursor': selected[-1].seq if selected else after,
                'has_more': len(rows) > self.page_size,
            }

    def snapshot(self, *, account_id: str) -> dict:
        """当前资料和增量游标共享一个读取事务，历史正文单独分页。"""
        with self.database.session() as session:
            cursor = self._latest(session = session, account_id = account_id)
            rows = session.scalars(statement = select(SyncProjection).where(
                SyncProjection.account_id == account_id,
            ).order_by(SyncProjection.seq))
            return {'events': [self._value(row) for row in rows], 'cursor': cursor, 'has_more': False}

    @staticmethod
    def _value(row: SyncProjection | SyncEvent) -> dict:
        fields = ('seq', 'id', 'account_id', 'kind', 'entity_id', 'payload', 'created_at')
        return {key: getattr(row, key) for key in fields}

    def _page(self, *, session: Session, account_id: str, selected: list[SyncEvent]) -> list[dict]:
        from aichat.modules.chat.access import visible_records
        from aichat.modules.chat.messages import message_payloads

        messages = {row.entity_id for row in selected if row.kind == 'message.upsert'}
        records = {}
        if messages:
            allowed = session.execute(statement = select(Message, Conversation.kind).join(
                Conversation, Conversation.id == Message.conversation_id,
            ).where(
                Message.id.in_(messages),
                visible_records(account_id = account_id, message_seq = Message.seq),
            )).all()
            for personal in (False, True):
                rows = [message for message, kind in allowed
                        if (kind in (ConversationKind.PRIVATE, ConversationKind.GROUP)) == personal]
                if rows:
                    records.update((value['id'], value) for value in message_payloads(
                        session = session, rows = rows, include_notes = personal,
                    ))
        latest = {
            (family, row.entity_id): row.seq
            for row in selected
            if (family := row.kind.partition('.')[0]) in CURRENT_FAMILIES
        }
        current = {}
        if latest:
            projections = session.scalars(statement = select(SyncProjection).where(
                SyncProjection.account_id == account_id,
                tuple_(SyncProjection.family, SyncProjection.entity_id).in_(list(latest)),
            ))
            current = {(row.family, row.entity_id): row for row in projections}
        result = []
        for row in selected:
            if row.kind == 'message.upsert':
                if row.entity_id in records:
                    result.append(self._value(row) | {'payload': records[row.entity_id]})
            elif (family := row.kind.partition('.')[0]) in CURRENT_FAMILIES:
                key = (family, row.entity_id)
                if row.seq == latest[key]:
                    value = current[key]
                    result.append(self._value(row) | {'kind': value.kind, 'payload': value.payload})
            else:
                result.append(self._value(row))
        return result

    def prune(self, *, cutoff: datetime) -> int:
        """批量截断过期事件并记录各账号恢复起点。"""
        expired = select(SyncEvent.seq).where(SyncEvent.created_at < cutoff.isoformat()).order_by(
            SyncEvent.created_at, SyncEvent.seq,
        ).limit(5000)
        with self.database.session(write = True) as session:
            rows = session.execute(statement = select(SyncEvent.account_id, func.max(SyncEvent.seq)).where(
                SyncEvent.seq.in_(expired),
            ).group_by(SyncEvent.account_id)).all()
            for account_id, seq in rows:
                session.execute(statement = insert(SyncFloor).values(account_id = account_id, seq = seq)
                    .on_conflict_do_update(index_elements = ('account_id',), set_ = {'seq': func.max(SyncFloor.seq, seq)}))
            return session.execute(statement = delete(SyncEvent).where(SyncEvent.seq.in_(expired))).rowcount

    async def serve(self) -> None:
        while True:
            count = await asyncio.to_thread(self.prune, cutoff = datetime.now(tz = timezone.utc) - self.retention)
            await asyncio.sleep(delay = 1 if count == 5000 else 600)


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

    def notify_committed(self, account_ids: set[str]) -> None:
        """唤醒本次持久事务涉及的账号。"""
        for account_id in account_ids:
            self.notify(account_id = account_id)

    def set_typing(self, *, account_id: str, conversation_id: str, active: bool) -> None:
        conversations = self.typing.setdefault(account_id, set())
        if active:
            conversations.add(conversation_id)
        else:
            conversations.discard(conversation_id)
        if not conversations:
            self.typing.pop(account_id, None)
        self.notify(account_id = account_id)
