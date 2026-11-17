"""统一计算私聊及群聊的可读边界。"""

from dataclasses import dataclass

from sqlalchemy import select
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.storage.groups import GroupMember, GroupRoom
from aichat.storage.tables import Conversation, Message, Role


@dataclass(frozen = True)
class MemoryScope:
    """调用者已绑定账号和当前角色，来源只能从其权限中选择。"""

    account_id: str
    role_id: str
    conversation_id: str | None = None
    include_dissolved: bool = False


@dataclass(frozen = True)
class Access:
    """群退出后，原文和向量均使用相同的截止位置。"""

    role: Role
    conversation_id: str
    room: GroupRoom | None = None
    cutoff: int | None = None
    cutoff_time: str | None = None

    def messages(self):
        query = select(Message).where(Message.conversation_id == self.conversation_id)
        return query if self.cutoff is None else query.where(Message.seq <= self.cutoff)


def owned_role(*, session: Session, scope: MemoryScope) -> Role:
    role = session.scalar(
        statement = select(Role).where(
            Role.id == scope.role_id,
            Role.account_id == scope.account_id,
            Role.state != 'revoked',
        )
    )
    if role is None:
        raise AccountError(message = '找不到该角色的记忆', status = 404)
    return role


def access(*, session: Session, scope: MemoryScope) -> Access:
    role = owned_role(session = session, scope = scope)
    conversation_id = scope.conversation_id or role.conversation_id
    if conversation_id == role.conversation_id:
        return Access(role = role, conversation_id = conversation_id)
    match = session.execute(
        statement = select(GroupRoom, GroupMember)
        .join(GroupMember, GroupMember.group_id == GroupRoom.id)
        .join(Conversation, Conversation.id == GroupRoom.id)
        .where(
            GroupRoom.id == conversation_id,
            GroupMember.role_id == role.id,
            Conversation.account_id == scope.account_id,
        )
    ).one_or_none()
    if match is None or (match[0].state == 'dissolved' and not scope.include_dissolved):
        raise AccountError(message = '找不到该记忆来源', status = 404)
    room, member = match
    return Access(
        role = role,
        conversation_id = room.id,
        room = room,
        cutoff = member.history_until,
        cutoff_time = member.history_at,
    )


def sources(*, session: Session, scope: MemoryScope) -> list[dict]:
    role = owned_role(session = session, scope = scope)
    query = (
        select(GroupRoom, GroupMember)
        .join(GroupMember, GroupMember.group_id == GroupRoom.id)
        .join(Conversation, Conversation.id == GroupRoom.id)
        .where(GroupMember.role_id == role.id, Conversation.account_id == scope.account_id)
        .order_by(GroupRoom.created_at.desc())
    )
    if not scope.include_dissolved:
        query = query.where(GroupRoom.state != 'dissolved')
    return [
        {'id': role.conversation_id, 'title': '私聊', 'source': 'private_chat', 'state': role.state}
    ] + [
        {
            'id': room.id,
            'title': room.title,
            'source': 'group_chat',
            'state': room.state if member.active else 'left',
        }
        for room, member in session.execute(statement = query)
    ]
