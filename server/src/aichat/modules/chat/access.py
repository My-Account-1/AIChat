"""会话成员资格由真人私聊关系或个人会话所有权决定。"""

from dataclasses import dataclass

from sqlalchemy import exists, select
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.storage.contacts import DirectContact, DirectMember
from aichat.storage.tables import Conversation, Message


@dataclass(frozen = True)
class ChatAccess:
    """当前账号可见的会话与独立的真人成员状态。"""

    conversation: Conversation
    member: DirectMember | None = None
    contact: DirectContact | None = None


def direct_members(*, session: Session, contact_id: str) -> list[DirectMember]:
    return list(session.scalars(
        statement = select(DirectMember).where(DirectMember.contact_id == contact_id)
    ))


def direct_state(*, contact: DirectContact, members: list[DirectMember]) -> str:
    if not contact.active:
        return 'removed'
    return 'inactive' if any(member.stopped for member in members) else 'active'


def visible_conversation(*, account_id: str, conversation_id):
    """同一成员条件用于聊天和附件，不依赖真人私聊的创建者。"""
    shared = exists().where(DirectContact.id == conversation_id)
    member = exists().where(
        DirectMember.contact_id == conversation_id,
        DirectMember.account_id == account_id,
        DirectMember.hidden.is_(False),
    )
    return (member | (~shared & (Conversation.account_id == account_id)))


def require_chat(*, session: Session, conversation_id: str, account_id: str) -> ChatAccess:
    conversation = session.scalar(
        statement = select(Conversation).where(
            Conversation.id == conversation_id,
            visible_conversation(account_id = account_id, conversation_id = Conversation.id),
        )
    )
    if conversation is None:
        raise AccountError(message = '会话不存在', status = 404)
    member = session.get(entity = DirectMember, ident = (conversation_id, account_id))
    if member is None:
        return ChatAccess(conversation = conversation)
    return ChatAccess(
        conversation = conversation,
        member = member,
        contact = session.get(entity = DirectContact, ident = conversation_id),
    )


def message_audience(*, session: Session, message: Message) -> tuple[str, ...]:
    """共享记录只投递给当前入口仍可见的成员。"""
    members = direct_members(session = session, contact_id = message.conversation_id)
    if not members:
        return (message.account_id,)
    return tuple(member.account_id for member in members if not member.hidden)
