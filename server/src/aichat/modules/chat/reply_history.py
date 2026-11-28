"""组装角色在本轮能看到的原消息、直接引用及附件。"""

import math
from dataclasses import dataclass

from sqlalchemy import func, select
from sqlalchemy.orm import Session, aliased

from aichat.modules.chat.messages import message_payload, read_links
from aichat.modules.media.assets import attached
from aichat.storage.media import Asset, MessageAsset
from aichat.storage.memory import MessageReference
from aichat.storage.tables import Message


def estimate_tokens(*, text: str) -> int:
    """近期窗口采用中英文估算，实际计费使用供应商用量。"""
    return math.ceil(sum(1 if ord(character) > 127 else 0.35 for character in text))


def _reference_records(*, scope, source):
    """读取范围与消息顺序同时约束引文和待解析文件。"""
    target = scope.subquery()
    return target, (
        select(target)
        .select_from(MessageReference)
        .join(target, target.c.id == MessageReference.target_id)
        .where(
            MessageReference.message_id == source.id,
            target.c.conversation_id == source.conversation_id,
            target.c.seq < source.seq,
        )
    )


def ready_inputs(*, incoming, scope, prepared: list[str]):
    """晚到且带真实文件的输入下轮再读，给已准备和可直接合入的消息留出窗口。"""
    own_file = (
        select(Asset.id)
        .join(MessageAsset, MessageAsset.asset_id == Asset.id)
        .where(MessageAsset.message_id == Message.id, Asset.kind == 'file')
        .exists()
    )
    target, reference = _reference_records(scope = scope, source = Message)
    quoted_file = (
        reference.join(MessageAsset, MessageAsset.message_id == target.c.id)
        .join(Asset, Asset.id == MessageAsset.asset_id)
        .where(Asset.kind == 'file')
        .exists()
    )
    return incoming.where(Message.id.in_(prepared) | (~own_file & ~quoted_file))


class ReplyHistory:
    """一次会话读取共用引用目标，附件只为最终选中的消息装配。"""

    def __init__(self, *, session: Session, scope, candidates: list[Message]) -> None:
        self.session = session
        self.links = read_links(session = session, rows = candidates)
        sources = [message_id for message_id, link in self.links.items() if link.reference]
        self.targets = {}
        if sources:
            source = aliased(Message)
            target, reference = _reference_records(scope = scope, source = source)
            rows = session.execute(
                statement = reference.join_from(MessageReference, source, source.id == MessageReference.message_id)
                .where(source.id.in_(sources))
                .with_only_columns(
                    target.c.id,
                    target.c.seq,
                    target.c.sender_name,
                    target.c.sender_kind,
                    target.c.created_at,
                    func.substr(target.c.text, 1, 160).label('excerpt'),
                )
                .distinct()
            )
            self.targets = {row.id: dict(row._mapping) for row in rows}
        self.excerpts: dict[str, str] = {}

    def target(self, message: Message) -> dict | None:
        target = self.targets.get(self.links[message.id].reference)
        if target and target['seq'] < message.seq:
            return target
        return None

    def reserve_quote(self, *, message: Message, remaining: int, selected_ids: set[str]) -> int:
        """有限的旧原文先让给本轮输入，同一个目标只占一次预算。"""
        target = self.target(message)
        if not target or target['id'] in selected_ids or target['id'] in self.excerpts:
            return 0
        excerpt = target['excerpt']
        size = estimate_tokens(text = excerpt)
        if size > remaining:
            excerpt = excerpt[:max(0, remaining)]
            size = estimate_tokens(text = excerpt)
        self.excerpts[target['id']] = excerpt
        return size

    def snapshot(self, *, rows: list[Message], include_notes: bool) -> dict:
        """按选中消息保存可读的引用资料，保留独立的输入 ID。"""
        references = {}
        for message in rows:
            target = self.target(message)
            if target:
                references[target['id']] = target
        assets = attached(
            session = self.session,
            message_ids = list({row.id for row in rows} | references.keys()),
            include_notes = include_notes,
        )
        return {
            'messages': [
                message_payload(row, links = self.links[row.id], asset = assets.get(row.id)) for row in rows
            ],
            'reference_targets': {
                target_id: target | {
                    'excerpt': self.excerpts.get(target_id, ''),
                    'asset': assets.get(target_id),
                }
                for target_id, target in references.items()
            },
        }


def reference_target(*, context: dict, message: dict) -> dict | None:
    target = context['reference_targets'].get(message['reference_id'])
    if target and target['seq'] < message['seq']:
        return target
    return None


def _attachment_sources(*, context: dict, message: dict) -> list[dict]:
    """读取发送的附件和直接引用的附件，顺序优先本条消息。"""
    target = reference_target(context = context, message = message)
    return [source for source in (message, target) if source and source['asset']]


@dataclass(frozen = True)
class ReplyAttachment:
    """附件作者取自原件，窗口外的原件随引用它的消息送入模型。"""

    message_id: str
    sender_kind: str
    asset: dict
    requested: bool


def reply_attachments(*, context: dict) -> list[ReplyAttachment]:
    """先给本轮输入与引用预留媒体名额，再考虑近期历史。"""
    messages = context['messages']
    visible = {message['id'] for message in messages}
    inputs = set(context['input_ids'])
    attachments = {}
    for message in reversed(messages):
        if message['id'] in inputs:
            for source in _attachment_sources(context = context, message = message):
                asset = source['asset']
                attachments.setdefault(asset['id'], ReplyAttachment(
                    message_id = source['id'] if source['id'] in visible else message['id'],
                    sender_kind = source['sender_kind'],
                    asset = asset,
                    requested = True,
                ))
    for message in reversed(messages):
        if asset := message['asset']:
            attachments.setdefault(asset['id'], ReplyAttachment(
                message_id = message['id'],
                sender_kind = message['sender_kind'],
                asset = asset,
                requested = False,
            ))
    return list(attachments.values())
