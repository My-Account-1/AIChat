"""持久事件分页与轻量实时唤醒。"""

import asyncio
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from uuid import uuid4

from sqlalchemy import delete, func, or_, select, tuple_
from sqlalchemy.dialects.sqlite import insert
from sqlalchemy.orm import Session

from aichat.contract import SyncKind
from aichat.storage.database import Database
from aichat.storage.shared_groups import avatar_contents
from aichat.storage.tables import Conversation, Message, SyncEvent, SyncFloor, SyncProjection

AVATAR_ATTACHED = '_avatar_attached'


def projection_value(*, kind: SyncKind, payload: dict, seq: int) -> dict:
    """需要立即落地的资料回执与同步正文使用同一个版本。"""
    if kind is SyncKind.PRESET_DELETED:
        return payload | {'projection_seq': seq, 'deleted': True}
    if kind in (
        SyncKind.PROFILE, SyncKind.GROUP, SyncKind.ROLE, SyncKind.PRESET,
        SyncKind.ACTIVITY_LIMITS, SyncKind.DEFAULTS,
    ):
        return payload | {'projection_seq': seq}
    return payload


def current_projection(
    *, session: Session, account_id: str, kind: SyncKind, entity_id: str, fallback: dict | None = None,
) -> dict:
    """登录和幂等重试读取已提交的资料及其实际版本。"""
    value = session.get(entity = SyncProjection, ident = (account_id, kind.family, entity_id))
    if value is None and fallback is not None:
        return projection_value(kind = kind, payload = fallback, seq = 0)
    return projection_value(kind = SyncKind(value.kind), payload = value.payload, seq = value.seq)


def emit(
    *, session: Session, account_id: str, kind: str, entity_id: str, payload: dict, event_fields: dict | None = None,
) -> dict:
    """业务实体、轻量收件事件和当前投影共用一次事务。"""
    kind = SyncKind(kind)
    family = kind.family
    event_payload = {} if kind.replays_current else payload
    if event_fields is not None:
        event_payload = event_payload | event_fields
    event = SyncEvent(
        id = str(uuid4()),
        account_id = account_id,
        kind = kind,
        entity_id = entity_id,
        payload = event_payload,
        created_at = datetime.now(tz = timezone.utc).isoformat(),
    )
    session.add(instance = event)
    session.info.setdefault('sync_recipients', set()).add(account_id)
    if kind is SyncKind.MESSAGE or kind.family == 'moment':
        return payload
    session.flush()
    projection = {
        'seq': event.seq, 'id': event.id, 'kind': kind, 'payload': payload, 'created_at': event.created_at,
    }
    session.execute(statement = insert(SyncProjection).values(
        account_id = account_id, family = family, entity_id = entity_id, **projection,
    ).on_conflict_do_update(
        index_elements = ('account_id', 'family', 'entity_id'), set_ = projection,
    ))
    return projection_value(kind = kind, payload = payload, seq = event.seq)


def _sync_floor(*, session: Session, account_id: str) -> int:
    record = session.get(entity = SyncFloor, ident = account_id)
    return record.seq if record is not None else 0


def sync_cursor(*, session: Session, account_id: str) -> int:
    """在当前读取事务中返回账号最新的同步位置。"""
    retained = session.scalar(statement = select(func.max(SyncEvent.seq)).where(
        SyncEvent.account_id == account_id,
    ))
    return max(retained or 0, _sync_floor(session = session, account_id = account_id))


class SyncLog:
    """按账号读取当前投影，游标记录已扫描的位置。"""

    def __init__(self, *, database: Database, page_size: int, retention_days: int) -> None:
        self.database = database
        self.page_size = page_size
        self.retention = timedelta(days = retention_days)

    def latest(self, *, account_id: str) -> int:
        with self.database.session() as session:
            return sync_cursor(session = session, account_id = account_id)

    def read(self, *, account_id: str, after: int) -> dict:
        with self.database.session() as session:
            floor = _sync_floor(session = session, account_id = account_id)
            if after < floor or after > sync_cursor(session = session, account_id = account_id):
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
                'character_avatars': avatar_contents(session = session, ids = (
                    row.payload['avatar_id'] for row in selected if row.payload.get(AVATAR_ATTACHED)
                )),
            }

    def snapshot(self, *, account_id: str, recover_unread: bool = False) -> dict:
        """当前资料和增量游标共享一个读取事务，历史正文单独分页。"""
        with self.database.session() as session:
            cursor = sync_cursor(session = session, account_id = account_id)
            rows = list(session.scalars(statement = select(SyncProjection).where(
                SyncProjection.account_id == account_id,
            ).order_by(SyncProjection.seq)))
            recent = self._recent_unread(session = session, account_id = account_id, rows = rows) if recover_unread else []
            return {
                'events': [self._value(row) for row in rows],
                'cursor': cursor,
                'has_more': False,
                'recent_unread': recent,
                'character_avatars': avatar_contents(session = session, ids = (
                    row.payload['avatar_id'] for row in rows if row.kind in (SyncKind.ROLE, SyncKind.PRESET)
                )),
            }

    def _recent_unread(self, *, session: Session, account_id: str, rows: list[SyncProjection]) -> list[dict]:
        """过期游标按会话保留一条仍可访问的未读消息，用于恢复通知。"""
        from aichat.modules.chat.access import visible_records

        unread = sorted(
            (row.payload for row in rows if row.kind == SyncKind.CONVERSATION
             and row.payload['state'] == 'active' and row.payload['unread'] > 0),
            key = lambda value: value['last_seq'], reverse = True,
        )[:32]
        if not unread:
            return []
        eligible = select(
            Message.id,
            func.row_number().over(partition_by = Message.conversation_id, order_by = Message.seq.desc()).label('rank'),
        ).join(Conversation, Conversation.id == Message.conversation_id).where(
            Message.sender_id != account_id,
            visible_records(account_id = account_id, message_seq = Message.seq),
            or_(*(
                (Message.conversation_id == value['id']) & (Message.seq > value['read_seq'])
                for value in unread
            )),
        ).subquery()
        picked = session.execute(statement = select(Message, Conversation.kind).join(
            eligible, eligible.c.id == Message.id,
        ).join(Conversation, Conversation.id == Message.conversation_id).where(eligible.c.rank == 1)).all()
        return list(self._message_values(session = session, allowed = picked).values())

    @staticmethod
    def _value(row: SyncProjection | SyncEvent) -> dict:
        fields = ('seq', 'id', 'account_id', 'kind', 'entity_id', 'payload', 'created_at')
        payload = row.payload
        if AVATAR_ATTACHED in payload:
            payload = {key: value for key, value in payload.items() if key != AVATAR_ATTACHED}
        return {key: getattr(row, key) for key in fields} | {
            'payload': projection_value(kind = SyncKind(row.kind), payload = payload, seq = row.seq),
        }

    def _page(self, *, session: Session, account_id: str, selected: list[SyncEvent]) -> list[dict]:
        from aichat.modules.chat.access import visible_records
        from aichat.modules.moments.store import visible_moment_events

        selected_kinds = [(row, SyncKind(row.kind)) for row in selected]
        moments = [row for row, kind in selected_kinds if kind.family == 'moment']
        moment_payloads = visible_moment_events(
            session = session, account_id = account_id, events = moments,
        ) if moments else {}
        messages = {row.entity_id for row, kind in selected_kinds if kind is SyncKind.MESSAGE}
        records = {}
        if messages:
            allowed = session.execute(statement = select(Message, Conversation.kind).join(
                Conversation, Conversation.id == Message.conversation_id,
            ).where(
                Message.id.in_(messages),
                visible_records(account_id = account_id, message_seq = Message.seq),
            )).all()
            records = self._message_values(session = session, allowed = allowed)
        latest = {
            (kind.family, row.entity_id): row.seq
            for row, kind in selected_kinds if kind.replays_current
        }
        current = {}
        if latest:
            projections = session.scalars(statement = select(SyncProjection).where(
                SyncProjection.account_id == account_id,
                tuple_(SyncProjection.family, SyncProjection.entity_id).in_(list(latest)),
            ))
            current = {(row.family, row.entity_id): row for row in projections}
        result = []
        for row, kind in selected_kinds:
            if kind is SyncKind.MESSAGE:
                if row.entity_id in records:
                    payload = records[row.entity_id]
                    if 'delivery_membership_id' in row.payload:
                        payload = payload | {'delivery_membership_id': row.payload['delivery_membership_id']}
                    result.append(self._value(row) | {'payload': payload})
            elif kind.family == 'moment':
                if row.seq in moment_payloads:
                    result.append(self._value(row) | {'payload': moment_payloads[row.seq]})
            elif kind.replays_current:
                key = (kind.family, row.entity_id)
                if row.seq == latest[key]:
                    value = current[key]
                    result.append(self._value(row) | {'kind': value.kind, 'payload': self._value(value)['payload']})
            else:
                result.append(self._value(row))
        return result

    @staticmethod
    def _message_values(*, session: Session, allowed) -> dict[str, dict]:
        from aichat.modules.chat.access import exposes_media_notes
        from aichat.modules.chat.messages import message_payloads

        records = {}
        for personal in (False, True):
            rows = [message for message, kind in allowed if exposes_media_notes(kind) == personal]
            if rows:
                records.update((value['id'], value) for value in message_payloads(
                    session = session, rows = rows, include_notes = personal,
                ))
        return records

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
