"""会话成员资格及消息历史的授权范围。"""

from dataclasses import dataclass

from sqlalchemy import exists, select
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.storage.contacts import DirectContact, DirectMember
from aichat.storage.shared_groups import SharedMember, SharedRoom
from aichat.storage.tables import Account, Conversation, Message


@dataclass(frozen = True)
class ChatAccess:
    """当前账号可见的会话与独立的真人成员状态。"""

    conversation: Conversation
    member: DirectMember | None = None
    contact: DirectContact | None = None
    shared: SharedMember | None = None

    @property
    def include_notes(self) -> bool:
        return self.member is None and self.shared is None

    def records(self):
        scope = select(Message).where(Message.conversation_id == self.conversation.id)
        if self.shared is not None and self.shared.cutoff is not None:
            scope = scope.where(Message.seq <= self.shared.cutoff)
        return scope


def direct_members(*, session: Session, contact_id: str) -> list[DirectMember]:
    return list(session.scalars(
        statement = select(DirectMember).where(DirectMember.contact_id == contact_id)
    ))


def direct_state(*, contact: DirectContact, members: list[DirectMember]) -> str:
    if not contact.active:
        return 'removed'
    return 'inactive' if any(member.stopped for member in members) else 'active'


def visible_conversation(*, account_id: str, message_seq = None):
    """聊天和附件按成员资格授权，指定消息时使用同一截止位置。"""
    conversation_id = Conversation.id
    direct = exists().where(DirectContact.id == conversation_id)
    shared = exists().where(SharedRoom.id == conversation_id)
    member = exists().where(
        DirectMember.contact_id == conversation_id,
        DirectMember.account_id == account_id,
        DirectMember.hidden.is_(False),
    )
    group_member = exists().where(
        SharedMember.group_id == conversation_id, SharedMember.account_id == account_id,
    )
    if message_seq is not None:
        group_member = group_member.where(SharedMember.cutoff.is_(None) | (message_seq <= SharedMember.cutoff))
    return member | group_member | (~direct & ~shared & (Conversation.account_id == account_id))


def require_chat(*, session: Session, conversation_id: str, account_id: str) -> ChatAccess:
    conversation = session.scalar(
        statement = select(Conversation).where(
            Conversation.id == conversation_id,
            visible_conversation(account_id = account_id),
        )
    )
    if conversation is None:
        raise AccountError(message = '会话不存在', status = 404)
    member = session.get(entity = DirectMember, ident = (conversation_id, account_id))
    if member is None:
        return ChatAccess(
            conversation = conversation,
            shared = session.get(entity = SharedMember, ident = (conversation_id, account_id)),
        )
    return ChatAccess(
        conversation = conversation,
        member = member,
        contact = session.get(entity = DirectContact, ident = conversation_id),
    )


def shared_recipients(*, session: Session, group_id: str) -> tuple[str, ...]:
    return tuple(session.scalars(statement = select(SharedMember.account_id).where(
        SharedMember.group_id == group_id, SharedMember.cutoff.is_(None),
    )))


def shared_roster(*, session: Session, group_id: str):
    return session.execute(statement = select(SharedMember, Account).join(
        Account, Account.id == SharedMember.account_id,
    ).where(
        SharedMember.group_id == group_id, SharedMember.cutoff.is_(None),
    ).order_by(SharedMember.joined_seq, SharedMember.account_id)).all()


def human_conversations(*, session: Session, ids: set[str]) -> set[str]:
    return set(session.scalars(statement = select(DirectContact.id).where(
        DirectContact.id.in_(ids),
    ).union_all(select(SharedRoom.id).where(SharedRoom.id.in_(ids)))))


def message_audience(*, session: Session, message: Message) -> tuple[str, ...]:
    """共享记录只投递给当前入口仍可见的成员。"""
    if session.get(entity = SharedRoom, ident = message.conversation_id) is not None:
        return shared_recipients(session = session, group_id = message.conversation_id)
    members = direct_members(session = session, contact_id = message.conversation_id)
    if not members:
        return (message.account_id,)
    return tuple(member.account_id for member in members if not member.hidden)
