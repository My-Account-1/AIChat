"""聊天事实、会话投影和用户提交。"""

import time
from datetime import datetime, timezone
from uuid import uuid4

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.storage.database import Database
from aichat.modules.chat.messages import (
    Links,
    message_payload,
    message_payloads,
    read_links,
    save_links,
)
from aichat.modules.groups.relations import members, model_roster
from aichat.modules.groups.routing import ensure_group_task
from aichat.modules.media.assets import asset_payload, resolve_asset
from aichat.storage.groups import GroupRoom
from aichat.storage.media import Asset, MessageAsset
from aichat.modules.sync import emit
from aichat.storage.tables import (
    OPEN_REPLY_STATES,
    Account,
    Appointment,
    Conversation,
    Message,
    ReplyTask,
    Role,
)

def now_text() -> str:
    return datetime.now(tz = timezone.utc).isoformat()


def pending_messages(*, conversation_id: str):
    return select(Message).where(
        Message.conversation_id == conversation_id,
        Message.sender_kind == 'user',
        Message.handled_by.is_(None),
    )


class ChatStore:
    """接收用户消息，并在同一事务内发布记录及会话投影。"""

    def __init__(self, *, database: Database) -> None:
        self.database = database

    def conversation(
        self, *, session: Session, conversation_id: str, account_id: str
    ) -> Conversation:
        conversation = session.scalar(
            statement = select(Conversation).where(
                Conversation.id == conversation_id, Conversation.account_id == account_id
            )
        )
        if conversation is None:
            raise AccountError(message = '会话不存在', status = 404)
        return conversation

    def _summary(self, *, session: Session, conversation: Conversation) -> dict:
        session.flush()
        room = (
            session.get(entity = GroupRoom, ident = conversation.id)
            if conversation.role_id is None
            else None
        )
        role = session.get(entity = Role, ident = conversation.role_id) if room is None else None
        last = session.scalar(
            statement = select(Message)
            .where(Message.conversation_id == conversation.id)
            .order_by(Message.seq.desc())
            .limit(1)
        )
        unread = session.scalar(
            statement = select(func.count())
            .select_from(Message)
            .where(
                Message.conversation_id == conversation.id,
                Message.sender_kind == 'role',
                Message.seq > conversation.read_seq,
            )
        )
        preview = last.text if last else ''
        if last and last.kind in ('image', 'voice', 'sticker', 'file'):
            preview = {'image': '[图片]', 'voice': '[语音]', 'sticker': '[表情]', 'file': '[文件]'}[last.kind]
        return {
            'id': conversation.id,
            'role_id': conversation.role_id,
            'state': room.state if room else role.state,
            'type': 'group' if room else 'private',
            'read_seq': conversation.read_seq,
            'unread': unread,
            'last_text': preview,
            'last_seq': last.seq if last else 0,
            'last_at': last.created_at if last else room.created_at if room else role.added_at,
            'reply_error': conversation.reply_error,
        }

    def emit_conversation(self, *, session: Session, conversation_id: str) -> dict:
        conversation = session.get(entity = Conversation, ident = conversation_id)
        value = self._summary(session = session, conversation = conversation)
        emit(
            session = session,
            account_id = conversation.account_id,
            kind = 'conversation.upsert',
            entity_id = conversation_id,
            payload = value,
        )
        return value

    def ensure_task(self, *, session: Session, conversation: Conversation) -> None:
        active = session.scalar(
            statement = select(ReplyTask.id).where(
                ReplyTask.conversation_id == conversation.id,
                ReplyTask.status.in_(OPEN_REPLY_STATES),
            )
        )
        pending = session.scalar(
            statement = pending_messages(conversation_id = conversation.id).limit(1)
        )
        role = session.get(entity = Role, ident = conversation.role_id)
        if active is None and pending is not None and role.state == 'active':
            session.add(
                instance = ReplyTask(
                    id = str(uuid4()),
                    account_id = conversation.account_id,
                    role_id = role.id,
                    conversation_id = conversation.id,
                    status = 'queued',
                    created_at = time.time(),
                )
            )

    def relationship_changed(self, *, session: Session, role: Role) -> None:
        """停用在事务内撤销发布资格，恢复只重新判断用户待处理输入。"""
        if role.state == 'active':
            self.ensure_task(
                session = session,
                conversation = session.get(entity = Conversation, ident = role.conversation_id),
            )
        else:
            session.execute(
                statement = update(ReplyTask)
                .where(
                    ReplyTask.conversation_id == role.conversation_id,
                    ReplyTask.status.in_(OPEN_REPLY_STATES),
                )
                .values(status = 'paused')
            )
            session.execute(
                statement = update(Appointment)
                .where(
                    Appointment.conversation_id == role.conversation_id,
                    Appointment.status == 'scheduled',
                )
                .values(status = 'cancelled')
            )
        self.emit_conversation(session = session, conversation_id = role.conversation_id)

    def interaction_state(self, *, session: Session, conversation: Conversation) -> str:
        if conversation.role_id is None:
            return session.get(entity = GroupRoom, ident = conversation.id).state
        return session.get(entity = Role, ident = conversation.role_id).state

    def send(
        self,
        *,
        account_id: str,
        conversation_id: str,
        message_id: str,
        text: str,
        mentioned_ids: frozenset[str] = frozenset(),
        reference_id: str | None = None,
        nudge_target_id: str | None = None,
        asset_id: str | None = None,
    ) -> dict:
        """同一消息 ID 重试返回同一条正式记录。"""
        links = Links(mentioned = mentioned_ids, reference = reference_id, nudge = nudge_target_id)
        with self.database.session(write = True) as session:
            conversation = self.conversation(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            state = self.interaction_state(session = session, conversation = conversation)
            if state in ('revoked', 'dissolved'):
                raise AccountError(message = '会话已关闭', status = 410)
            existing = session.scalar(statement = select(Message).where(Message.id == message_id))
            if existing is not None:
                attachment = session.get(entity = MessageAsset, ident = existing.id)
                if (
                    existing.account_id != account_id
                    or existing.conversation_id != conversation_id
                    or existing.sender_kind != 'user'
                    or (existing.kind != 'nudge' and existing.text != text)
                    or (existing.kind == 'nudge') != bool(nudge_target_id)
                    or (attachment.asset_id if attachment else None) != asset_id
                ):
                    raise AccountError(message = '消息重试内容不一致', status = 409)
                recorded = read_links(session = session, rows = [existing])[existing.id]
                if recorded != links:
                    raise AccountError(message = '消息重试关联不一致', status = 409)
                return message_payloads(session = session, rows = [existing])[0]
            if state != 'active':
                raise AccountError(message = '当前会话已停用', status = 409)

            user = session.get(entity = Account, ident = account_id)
            if conversation.role_id is None:
                room = session.get(entity = GroupRoom, ident = conversation_id)
                roster = model_roster(session = session, room = room, account_id = account_id)
                names = {person['id']: person['name'] for person in roster}
            else:
                role = session.get(entity = Role, ident = conversation.role_id)
                names = {account_id: user.nickname, role.id: role.config['nickname']}
            if mentioned_ids - names.keys() or (nudge_target_id and nudge_target_id not in names):
                raise AccountError(message = '目标身份不在此会话')
            if (
                reference_id
                and session.scalar(
                    statement = select(Message.id).where(
                        Message.id == reference_id,
                        Message.conversation_id == conversation_id,
                    )
                )
                is None
            ):
                raise AccountError(message = '引用的消息不在此会话')
            asset = resolve_asset(session = session, asset_id = asset_id, account_id = account_id) if asset_id else None
            message = Message(
                id = message_id,
                account_id = account_id,
                conversation_id = conversation_id,
                sender_id = account_id,
                sender_kind = 'user',
                sender_name = names[account_id],
                kind = 'nudge' if nudge_target_id else asset.kind if asset else 'text',
                nudge_target_id = nudge_target_id,
                text = f'拍了拍{names[nudge_target_id]}' if nudge_target_id else text,
                created_at = now_text(),
                received_at = time.time(),
            )
            value = self.publish_message(session = session, message = message, links = links, asset = asset)
            session.execute(
                statement = update(Appointment)
                .where(
                    Appointment.conversation_id == conversation_id,
                    Appointment.status == 'scheduled',
                )
                .values(status = 'cancelled')
            )
            conversation.reply_error = None
            if conversation.role_id is not None:
                self.ensure_task(session = session, conversation = conversation)
            self.emit_conversation(session = session, conversation_id = conversation_id)
            return value

    def publish_message(
        self, *, session: Session, message: Message, links: Links = Links(), asset: Asset | None = None
    ) -> dict:
        session.add(instance = message)
        session.flush()
        save_links(session = session, message_id = message.id, links = links)
        if asset is not None:
            session.add(instance = MessageAsset(message_id = message.id, asset_id = asset.id))
        value = message_payload(message, links = links, asset = asset_payload(asset) if asset else None)
        emit(
            session = session,
            account_id = message.account_id,
            kind = 'message.upsert',
            entity_id = message.id,
            payload = value,
        )
        return value

    def history(
        self, *, account_id: str, conversation_id: str, before: int | None = None, limit: int = 100
    ) -> list[dict]:
        with self.database.session() as session:
            conversation = self.conversation(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            if self.interaction_state(session = session, conversation = conversation) in (
                'revoked',
                'dissolved',
            ):
                raise AccountError(message = '会话已关闭', status = 410)
            rows = list(
                session.scalars(
                    statement = select(Message)
                    .where(
                        Message.conversation_id == conversation_id,
                        Message.seq < (before or 9223372036854775807),
                    )
                    .order_by(Message.seq.desc())
                    .limit(limit)
                )
            )
            return message_payloads(session = session, rows = list(reversed(rows)))

    def mark_read(self, *, account_id: str, conversation_id: str, seq: int) -> dict:
        with self.database.session(write = True) as session:
            conversation = self.conversation(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            latest = session.scalar(
                statement = select(func.coalesce(func.max(Message.seq), 0)).where(
                    Message.conversation_id == conversation_id
                )
            )
            target = min(seq, latest)
            if target <= conversation.read_seq:
                return self._summary(session = session, conversation = conversation)
            conversation.read_seq = target
            return self.emit_conversation(session = session, conversation_id = conversation_id)

    def retry(self, *, account_id: str, conversation_id: str) -> None:
        with self.database.session(write = True) as session:
            conversation = self.conversation(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            if self.interaction_state(session = session, conversation = conversation) != 'active':
                raise AccountError(message = '当前会话已停用', status = 409)
            if conversation.role_id is None:
                for member, _ in members(session = session, group_id = conversation_id):
                    ensure_group_task(
                        session = session, group_id = conversation_id, role_id = member.role_id
                    )
            else:
                self.ensure_task(session = session, conversation = conversation)
            conversation.reply_error = None
            self.emit_conversation(session = session, conversation_id = conversation_id)
