"""以消息序号翻页、查找和定位同一授权范围内的历史。"""

from sqlalchemy import func, or_, select
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.modules.chat.access import ChatAccess, visible_records
from aichat.modules.chat.messages import message_payloads
from aichat.storage.media import Asset, MessageAsset
from aichat.storage.tables import Conversation, Message


def page(
    *, session: Session, access: ChatAccess, limit: int, before: int | None,
    after: int | None, anchor_id: str | None,
) -> dict:
    scope = access.records()
    oldest, latest = session.execute(
        statement = scope.with_only_columns(func.min(Message.seq), func.max(Message.seq)),
    ).one()
    latest = latest or 0
    if anchor_id is not None:
        anchor = session.scalar(statement = scope.where(Message.id == anchor_id))
        if anchor is None:
            raise AccountError(message = '消息不存在', status = 404)
        older = list(session.scalars(statement = scope.where(
            Message.seq < anchor.seq,
        ).order_by(Message.seq.desc()).limit(limit // 2)))
        newer = list(session.scalars(statement = scope.where(
            Message.seq > anchor.seq,
        ).order_by(Message.seq).limit(limit - len(older) - 1)))
        rows = list(reversed(older)) + [anchor] + newer
    elif after is not None:
        rows = list(session.scalars(statement = scope.where(
            Message.seq > after,
        ).order_by(Message.seq).limit(limit)))
    else:
        query = scope.where(Message.seq < before) if before is not None else scope
        rows = list(reversed(list(session.scalars(
            statement = query.order_by(Message.seq.desc()).limit(limit)
        ))))
    if oldest is None:
        has_older = False
        has_newer = False
    elif rows:
        has_older = oldest < rows[0].seq
        has_newer = rows[-1].seq < latest
    else:
        has_older = after is not None and oldest <= after
        has_newer = before is not None and latest >= before
    return {
        'messages': message_payloads(session = session, rows = rows, include_notes = access.exposes_media_notes),
        'has_older': has_older,
        'has_newer': has_newer,
        'latest_seq': latest,
    }


def search(
    *, session: Session, access: ChatAccess, query: str, before: int | None, limit: int,
) -> dict:
    return _matches(
        session = session, scope = access.records(), query = query,
        before = before, limit = limit, include_notes = access.exposes_media_notes,
    )


def search_visible(*, session: Session, account_id: str, query: str, before: int | None, limit: int) -> dict:
    """全局搜索沿用当前可见会话与各自的历史截止位置。"""
    scope = (
        select(Message).join(Conversation, Conversation.id == Message.conversation_id)
        .where(visible_records(account_id = account_id, message_seq = Message.seq))
    )
    return _matches(
        session = session, scope = scope, query = query, before = before, limit = limit, include_notes = False,
    )


def _matches(*, session: Session, scope, query: str, before: int | None, limit: int, include_notes: bool) -> dict:
    term = func.search_fold(query)
    scope = scope.outerjoin(MessageAsset, MessageAsset.message_id == Message.id).outerjoin(
        Asset, Asset.id == MessageAsset.asset_id,
    ).where(or_(
        func.instr(func.search_fold(Message.text), term) > 0,
        func.instr(func.search_fold(Asset.name), term) > 0,
    ))
    if before is not None:
        scope = scope.where(Message.seq < before)
    found = list(session.scalars(statement = scope.order_by(Message.seq.desc()).limit(limit + 1)))
    rows = found[:limit]
    return {
        'messages': message_payloads(session = session, rows = rows, include_notes = include_notes),
        'next_before': rows[-1].seq if len(found) > limit else None,
    }
