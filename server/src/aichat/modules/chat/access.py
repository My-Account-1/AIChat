"""会话成员资格及消息历史的授权范围。"""

from dataclasses import dataclass

from sqlalchemy import exists, select
from sqlalchemy.orm import Session, load_only

from aichat.modules.accounts import AccountError
from aichat.storage.contacts import DirectContact, DirectMember
from aichat.storage.shared_groups import SharedMember
from aichat.storage.groups import GroupRoom
from aichat.storage.tables import Account, Conversation, ConversationKind, Message, Role


def exposes_media_notes(kind: ConversationKind) -> bool:
    """共享会话的消息投影只包含正式发送内容。"""
    return kind in (ConversationKind.PRIVATE, ConversationKind.GROUP)


@dataclass(frozen = True)
class ChatAccess:
    """当前账号可见的会话与独立的真人成员状态。"""

    conversation: Conversation
    member: DirectMember | None = None
    contact: DirectContact | None = None
    shared: SharedMember | None = None

    @property
    def exposes_media_notes(self) -> bool:
        return exposes_media_notes(self.conversation.kind)

    def interaction_state(self, *, session: Session) -> str:
        """私聊关系与群成员范围各自决定当前发言资格。"""
        if self.shared is not None:
            return 'active' if self.shared.cutoff is None else 'archived'
        if self.contact is not None:
            return direct_state(
                contact = self.contact,
                members = direct_members(session = session, contact_id = self.contact.id),
            )
        if self.conversation.kind == ConversationKind.GROUP:
            return session.get(entity = GroupRoom, ident = self.conversation.id).state
        return session.get(entity = Role, ident = self.conversation.role_id).state

    def require_send(self, *, session: Session, membership_id: str | None) -> None:
        """新消息在写入事务内使用当前成员代次与发言资格。"""
        if self.shared is not None:
            require_active_shared(self.shared)
        state = self.interaction_state(session = session)
        self.check_generation(membership_id = membership_id)
        if state != 'active':
            detail = '请重新添加好友后发送消息' if state == 'removed' else '当前会话已停用'
            raise AccountError(message = detail, status = 409)

    def check_generation(self, *, membership_id: str | None) -> None:
        """有关系代次的会话在写入时核对当前关系。"""
        if self.shared is not None:
            check_shared_generation(member = self.shared, membership_id = membership_id)
        if self.contact is not None and self.contact.accepted_id != membership_id:
            raise AccountError(message = '好友关系已更新', status = 409)

    def records(self):
        scope = select(Message).where(Message.conversation_id == self.conversation.id)
        if self.shared is not None and self.shared.cutoff is not None:
            scope = scope.where(Message.seq <= self.shared.cutoff)
        return scope


def require_shared_member(*, session: Session, group_id: str, account_id: str) -> SharedMember:
    """共享群管理、头像和会话读取使用同一个真人成员记录。"""
    member = session.get(entity = SharedMember, ident = (group_id, account_id))
    if member is None:
        raise AccountError(message = '群聊不存在', status = 404)
    return member


def require_active_shared(member: SharedMember) -> None:
    """共享群写入只允许当前成员。"""
    if member.cutoff is not None:
        raise AccountError(message = '当前群聊为只读历史', status = 409)


def check_shared_generation(*, member: SharedMember, membership_id: str | None) -> None:
    """新写入匹配共享群成员关系代次。"""
    if member.membership_id != membership_id:
        raise AccountError(message = '群成员关系已更新', status = 409)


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
    return (
        ((Conversation.kind == ConversationKind.HUMAN) & member)
        | ((Conversation.kind == ConversationKind.SHARED) & group_member)
        | (Conversation.kind.in_((ConversationKind.PRIVATE, ConversationKind.GROUP))
           & (Conversation.account_id == account_id))
    )


def _personal_entry_open():
    private_open = exists().where(Role.id == Conversation.role_id, Role.state != 'revoked')
    personal_open = exists().where(GroupRoom.id == Conversation.id, GroupRoom.state != 'dissolved')
    return (
        ((Conversation.kind != ConversationKind.PRIVATE) | private_open)
        & ((Conversation.kind != ConversationKind.GROUP) | personal_open)
    )


def visible_records(*, account_id: str, message_seq = None):
    """搜索、附件、摘要与同步使用相同的历史边界。"""
    return visible_conversation(account_id = account_id, message_seq = message_seq) & _personal_entry_open()


def require_chat(*, session: Session, conversation_id: str, account_id: str) -> ChatAccess:
    result = session.execute(
        statement = select(Conversation, _personal_entry_open()).where(
            Conversation.id == conversation_id,
            visible_conversation(account_id = account_id),
        )
    ).one_or_none()
    if result is None:
        raise AccountError(message = '会话不存在', status = 404)
    conversation, open_entry = result
    if not open_entry:
        raise AccountError(message = '会话已关闭', status = 410)
    if conversation.kind == ConversationKind.HUMAN:
        return ChatAccess(
            conversation = conversation,
            member = session.get(entity = DirectMember, ident = (conversation_id, account_id)),
            contact = session.get(entity = DirectContact, ident = conversation_id),
        )
    if conversation.kind == ConversationKind.SHARED:
        return ChatAccess(
            conversation = conversation,
            shared = require_shared_member(session = session, group_id = conversation_id, account_id = account_id),
        )
    return ChatAccess(conversation = conversation)


def shared_roster(*, session: Session, group_id: str, with_profiles: bool = True):
    statement = select(SharedMember, Account).join(
        Account, Account.id == SharedMember.account_id,
    ).where(
        SharedMember.group_id == group_id, SharedMember.cutoff.is_(None),
    ).order_by(SharedMember.joined_seq, SharedMember.account_id)
    fields = (Account.nickname, Account.username, Account.avatar_id) if with_profiles else (Account.nickname,)
    return session.execute(statement = statement.options(load_only(*fields))).all()


def message_delivery(*, session: Session, message: Message) -> dict[str, str | None]:
    """发布时登记各接收方实际收到消息的关系代次。"""
    kind = session.get(entity = Conversation, ident = message.conversation_id).kind
    if kind == ConversationKind.SHARED:
        return dict(session.execute(
            statement = select(SharedMember.account_id, SharedMember.membership_id).where(
                SharedMember.group_id == message.conversation_id,
                SharedMember.cutoff.is_(None),
            )
        ).all())
    if kind != ConversationKind.HUMAN:
        return {message.account_id: None}
    contact = session.get(entity = DirectContact, ident = message.conversation_id)
    return {
        member.account_id: contact.accepted_id
        for member in direct_members(session = session, contact_id = contact.id)
        if not member.hidden
    }
