"""消息关联、原文投影及明确指向。"""

from dataclasses import dataclass

from sqlalchemy import select
from sqlalchemy.orm import Session

from aichat.modules.media.assets import attached
from aichat.storage.media import Asset, MessageAsset
from aichat.storage.memory import MessageMention, MessageReference
from aichat.storage.tables import Message


def pending_messages(*, conversation_id: str):
    """私聊调度与回复阶段共用尚待处理的用户消息。"""
    return select(Message).where(
        Message.conversation_id == conversation_id,
        Message.sender_kind == 'user',
        Message.handled_by.is_(None),
    )


@dataclass(frozen = True)
class Links:
    """拍一拍、提及和引用各自保存，同样可明确指向角色。"""

    mentioned: frozenset[str] = frozenset()
    reference: str | None = None
    nudge: str | None = None


def read_links(*, session: Session, rows: list[Message]) -> dict[str, Links]:
    ids = [row.id for row in rows]
    mentions: dict[str, set[str]] = {}
    for message, target in session.execute(
        statement = select(MessageMention.message_id, MessageMention.target_id).where(
            MessageMention.message_id.in_(ids)
        )
    ):
        mentions.setdefault(message, set()).add(target)
    references = dict(
        session.execute(
            statement = select(MessageReference.message_id, MessageReference.target_id).where(
                MessageReference.message_id.in_(ids)
            )
        ).all()
    )
    return {
        row.id: Links(
            mentioned = frozenset(mentions.get(row.id, ())),
            reference = references.get(row.id),
            nudge = row.nudge_target_id,
        )
        for row in rows
    }


def save_links(*, session: Session, message_id: str, links: Links) -> None:
    session.add_all(
        instances = [
            MessageMention(message_id = message_id, target_id = target)
            for target in sorted(links.mentioned)
        ]
    )
    if links.reference:
        session.add(instance = MessageReference(message_id = message_id, target_id = links.reference))


def directed_targets(*, session: Session, links: dict[str, Links]) -> dict[str, set[str]]:
    references = {item.reference for item in links.values() if item.reference}
    authors = (
        dict(
            session.execute(
                statement = select(Message.id, Message.sender_id).where(Message.id.in_(references))
            ).all()
        )
        if references
        else {}
    )
    result = {}
    for message, value in links.items():
        targets = set(value.mentioned)
        if value.nudge:
            targets.add(value.nudge)
        if value.reference in authors:
            targets.add(authors[value.reference])
        result[message] = targets
    return result


def reference_previews(*, session: Session, links: dict[str, Links]) -> dict:
    """只返回组装气泡所需的摘要，旧引用无需下载整页。"""
    targets = {link.reference for link in links.values() if link.reference}
    if not targets:
        return {}
    rows = session.execute(statement = select(Message, Asset.name).outerjoin(
        MessageAsset, MessageAsset.message_id == Message.id,
    ).outerjoin(Asset, Asset.id == MessageAsset.asset_id).where(Message.id.in_(targets)))
    return {message.id: (message, filename) for message, filename in rows}


def message_payload(
    message: Message, *, links: Links = Links(), asset: dict | None = None, references: dict | None = None,
) -> dict:
    value = {
        name: getattr(message, name)
        for name in (
            'id',
            'seq',
            'conversation_id',
            'sender_id',
            'sender_kind',
            'sender_name',
            'kind',
            'text',
            'created_at',
        )
    }
    reference = references.get(links.reference) if references and links.reference else None
    preview = None
    if reference and reference[0].conversation_id == message.conversation_id and reference[0].seq < message.seq:
        original, filename = reference
        label = {'file': f'[文件] {filename}', 'image': '[图片]', 'voice': '[语音]', 'sticker': '[表情]'}
        preview = {
            'sender_id': original.sender_id,
            'sender_name': original.sender_name,
            'text': (original.text or label.get(original.kind, ''))[:160],
        }
    return value | {
        'reference_id': links.reference,
        'reference_preview': preview,
        'mentioned_ids': sorted(links.mentioned),
        'nudge_target_id': links.nudge,
        'asset': asset,
    }


def message_payloads(*, session: Session, rows: list[Message], include_notes: bool = True) -> list[dict]:
    if not rows:
        return []
    links = read_links(session = session, rows = rows)
    assets = attached(
        session = session, message_ids = [row.id for row in rows], include_notes = include_notes,
    )
    references = reference_previews(session = session, links = links)
    return [
        message_payload(row, links = links[row.id], asset = assets.get(row.id), references = references)
        for row in rows
    ]
