"""私聊事实、会话投影和用户提交。"""

import time
from datetime import datetime, timezone
from uuid import uuid4

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.storage.database import Database
from aichat.storage.memory import MessageMention, MessageReference
from aichat.modules.sync import emit
from aichat.storage.tables import (
    Account,
    Appointment,
    Conversation,
    Message,
    ReplyTask,
    Role,
)

ACTIVE = ('queued', 'preparing', 'replying', 'publishing')


def now_text() -> str:
    return datetime.now(tz = timezone.utc).isoformat()


def message_payload(message: Message) -> dict:
    return {
        name: getattr(message, name)
        for name in (
            'id',
            'seq',
            'conversation_id',
            'sender_id',
            'sender_kind',
            'sender_name',
            'text',
            'created_at',
        )
    }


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
        role = session.get(entity = Role, ident = conversation.role_id)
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
        return {
            'id': conversation.id,
            'role_id': conversation.role_id,
            'state': role.state,
            'read_seq': conversation.read_seq,
            'unread': unread,
            'last_text': last.text if last else '',
            'last_seq': last.seq if last else 0,
            'last_at': last.created_at if last else role.added_at,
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
                ReplyTask.role_id == conversation.role_id, ReplyTask.status.in_(ACTIVE)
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
                .where(ReplyTask.role_id == role.id, ReplyTask.status.in_(ACTIVE))
                .values(status = 'paused')
            )
            session.execute(
                statement = update(Appointment)
                .where(Appointment.role_id == role.id, Appointment.status == 'scheduled')
                .values(status = 'cancelled')
            )
        self.emit_conversation(session = session, conversation_id = role.conversation_id)

    def send(
        self,
        *,
        account_id: str,
        conversation_id: str,
        message_id: str,
        text: str,
        mentioned_ids: frozenset[str] = frozenset(),
        reference_id: str | None = None,
    ) -> dict:
        """同一消息 ID 重试返回已发布事实，不再触发第二个输入。"""
        with self.database.session(write = True) as session:
            conversation = self.conversation(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            existing = session.scalar(statement = select(Message).where(Message.id == message_id))
            if existing is not None:
                if (
                    existing.account_id != account_id
                    or existing.conversation_id != conversation_id
                    or existing.sender_kind != 'user'
                    or existing.text != text
                ):
                    raise AccountError(message = '消息重试内容不一致', status = 409)
                original_mentions = set(
                    session.scalars(
                        statement = select(MessageMention.target_id).where(
                            MessageMention.message_id == message_id
                        )
                    )
                )
                original_reference = session.scalar(
                    statement = select(MessageReference.target_id).where(
                        MessageReference.message_id == message_id
                    )
                )
                if original_mentions != mentioned_ids or original_reference != reference_id:
                    raise AccountError(message = '消息重试关联不一致', status = 409)
                return message_payload(existing)
            if session.get(entity = Role, ident = conversation.role_id).state != 'active':
                raise AccountError(message = '当前联系已停用', status = 409)
            if mentioned_ids - {account_id, conversation.role_id}:
                raise AccountError(message = '提及的身份不在此会话')
            if (
                reference_id
                and session.scalar(
                    statement = select(Message.id).where(
                        Message.id == reference_id, Message.conversation_id == conversation_id
                    )
                )
                is None
            ):
                raise AccountError(message = '引用的消息不在此会话')
            name = session.get(entity = Account, ident = account_id).nickname
            message = Message(
                id = message_id,
                account_id = account_id,
                conversation_id = conversation_id,
                sender_id = account_id,
                sender_kind = 'user',
                sender_name = name,
                text = text,
                created_at = now_text(),
                received_at = time.time(),
            )
            session.add(instance = message)
            session.flush()
            session.add_all(
                instances = [
                    MessageMention(message_id = message.id, target_id = target)
                    for target in sorted(mentioned_ids)
                ]
            )
            if reference_id:
                session.add(
                    instance = MessageReference(message_id = message.id, target_id = reference_id)
                )
            value = message_payload(message)
            emit(
                session = session,
                account_id = account_id,
                kind = 'message.upsert',
                entity_id = message_id,
                payload = value,
            )
            session.execute(
                statement = update(Appointment)
                .where(
                    Appointment.conversation_id == conversation_id,
                    Appointment.status == 'scheduled',
                )
                .values(status = 'cancelled')
            )
            conversation.reply_error = None
            self.ensure_task(session = session, conversation = conversation)
            self.emit_conversation(session = session, conversation_id = conversation_id)
            return value

    def history(
        self, *, account_id: str, conversation_id: str, before: int | None = None, limit: int = 100
    ) -> list[dict]:
        with self.database.session() as session:
            conversation = self.conversation(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            if session.get(entity = Role, ident = conversation.role_id).state == 'revoked':
                raise AccountError(message = '该账号已注销', status = 410)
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
            return [message_payload(row) for row in reversed(rows)]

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
            if session.get(entity = Role, ident = conversation.role_id).state != 'active':
                raise AccountError(message = '当前联系已停用', status = 409)
            self.ensure_task(session = session, conversation = conversation)
            conversation.reply_error = None
            self.emit_conversation(session = session, conversation_id = conversation_id)
