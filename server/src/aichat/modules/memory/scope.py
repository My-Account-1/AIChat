"""统一计算私聊及群聊的可读边界。"""

from collections.abc import Callable
from dataclasses import dataclass

from sqlalchemy import select
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.modules.sync import emit
from aichat.storage.groups import GroupMember, GroupRoom
from aichat.storage.memory import MemorySourceSetting
from aichat.storage.tables import Conversation, ConversationKind, Message, Role

MOMENTS = 'moments'


@dataclass(frozen = True)
class MemoryScope:
    """调用者已绑定账号和当前角色，来源只能从其权限中选择。"""

    account_id: str
    role_id: str
    conversation_id: str | None = None
    model_conversation_id: str | None = None


@dataclass(frozen = True)
class Access:
    """群退出后，原文和向量均使用相同的截止位置。"""

    role: Role
    conversation_id: str
    room: GroupRoom | None = None
    cutoff: int | None = None
    cutoff_time: str | None = None
    title: str = '私聊'
    shared: bool = False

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


def query_validator(*, session: Session, scope: MemoryScope) -> Callable[[Session], None]:
    """手动查询以发起时的角色记忆修订登记调用和确认结果。"""
    revision = owned_role(session = session, scope = scope).memory_revision

    def validate(current: Session) -> None:
        if owned_role(session = current, scope = scope).memory_revision != revision:
            raise AccountError(message = '记忆范围已变化，请重新搜索', status = 409)

    return validate


def cross_allowed(*, session: Session, role_id: str, source_id: str, shared: bool) -> bool:
    row = session.get(entity = MemorySourceSetting, ident = (role_id, source_id))
    return row.allowed if row else not shared


def authorize_source(*, session: Session, scope: MemoryScope, role: Role, source_id: str, shared: bool) -> None:
    """模型按实际执行会话选择来源，角色创建者仍可在记忆页管理所有来源。"""
    current = scope.model_conversation_id
    if current is None:
        return
    if current == MOMENTS:
        if source_id != MOMENTS:
            raise AccountError(message = '找不到该记忆来源', status = 404)
        return
    if current != role.conversation_id:
        room = session.get(entity = GroupRoom, ident = current)
        member = session.get(entity = GroupMember, ident = (current, role.id))
        if room is None or room.state != 'active' or member is None or not member.active:
            raise AccountError(message = '找不到该记忆来源', status = 404)
        if current != source_id and room.shared and (shared or not member.allow_personal_memory):
            raise AccountError(message = '找不到该记忆来源', status = 404)
    if source_id != current and not cross_allowed(
        session = session, role_id = role.id, source_id = source_id, shared = shared,
    ):
        raise AccountError(message = '找不到该记忆来源', status = 404)


def moment_role(*, session: Session, scope: MemoryScope) -> Role:
    role = owned_role(session = session, scope = scope)
    authorize_source(session = session, scope = scope, role = role, source_id = MOMENTS, shared = False)
    return role


def invalidate_memory(*, session: Session, role: Role) -> None:
    """同一修订使进行中的模型回合和创建者客户端重新读取范围。"""
    role.memory_revision += 1
    emit(
        session = session,
        account_id = role.account_id,
        kind = 'memory.upsert',
        entity_id = role.id,
        payload = {'id': role.id, 'revision': role.memory_revision},
    )


def access(*, session: Session, scope: MemoryScope) -> Access:
    role = owned_role(session = session, scope = scope)
    conversation_id = scope.conversation_id or role.conversation_id
    if conversation_id == role.conversation_id:
        authorize_source(
            session = session, scope = scope, role = role, source_id = conversation_id, shared = False,
        )
        return Access(role = role, conversation_id = conversation_id)
    match = session.execute(
        statement = select(GroupRoom, GroupMember, Conversation.kind)
        .join(GroupMember, GroupMember.group_id == GroupRoom.id)
        .join(Conversation, Conversation.id == GroupRoom.id)
        .where(
            GroupRoom.id == conversation_id,
            GroupMember.role_id == role.id,
        )
    ).one_or_none()
    if match is None:
        raise AccountError(message = '找不到该记忆来源', status = 404)
    room, member, kind = match
    shared = kind == ConversationKind.SHARED
    authorize_source(session = session, scope = scope, role = role, source_id = room.id, shared = shared)
    return Access(
        role = role,
        conversation_id = room.id,
        room = room,
        cutoff = member.history_until,
        cutoff_time = member.history_at,
        title = member.history_title or room.title,
        shared = shared,
    )


def sources(*, session: Session, scope: MemoryScope) -> list[dict]:
    role = owned_role(session = session, scope = scope)
    query = (
        select(GroupRoom, GroupMember, Conversation.kind)
        .join(GroupMember, GroupMember.group_id == GroupRoom.id)
        .join(Conversation, Conversation.id == GroupRoom.id)
        .where(GroupMember.role_id == role.id)
        .order_by(GroupRoom.created_at.desc())
    )
    values = [
        {'id': role.conversation_id, 'title': '私聊', 'source': 'private_chat', 'state': role.state},
        {'id': MOMENTS, 'title': '朋友圈', 'source': MOMENTS, 'state': 'active'},
    ] + [
        {
            'id': room.id,
            'title': member.history_title or room.title,
            'source': 'shared_chat' if kind == ConversationKind.SHARED else 'group_chat',
            'state': member.history_state or room.state,
        }
        for room, member, kind in session.execute(statement = query)
    ]
    result = []
    for value in values:
        shared = value['source'] == 'shared_chat'
        try:
            authorize_source(session = session, scope = scope, role = role, source_id = value['id'], shared = shared)
        except AccountError:
            continue
        result.append(value | {
            'cross_allowed': cross_allowed(session = session, role_id = role.id, source_id = value['id'], shared = shared),
        })
    return result
