"""群成员关系、用户操作及身份投影。"""

import time
from datetime import UTC, datetime
from typing import TYPE_CHECKING
from uuid import uuid4

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session

from aichat.config import Settings
from aichat.contract import SyncKind
from aichat.modules.accounts import AccountError
from aichat.modules.creation import check_creation_content, creation_fingerprint
from aichat.modules.memory.scope import invalidate_memory
from aichat.modules.moments.access import freeze_on_loss
from aichat.modules.activity.schedule import ActivitySchedule, cancel_wakes
from aichat.modules.sync import current_projection, emit
from aichat.storage.groups import GroupBoundary, GroupInput, GroupMember, GroupName, GroupRoom
from aichat.storage.shared_groups import SharedMember
from aichat.storage.tables import (
    OPEN_REPLY_STATES,
    Account,
    Conversation,
    ConversationKind,
    Message,
    ReplyTask,
    Role,
)

if TYPE_CHECKING:
    from aichat.modules.chat.conversations import ChatStore


def last_sequence(*, session: Session, group_id: str) -> int:
    return session.scalar(
        statement = select(func.coalesce(func.max(Message.seq), 0)).where(
            Message.conversation_id == group_id
        )
    )


def members(
    *, session: Session, group_id: str, active: bool = True
) -> list[tuple[GroupMember, Role]]:
    query = (
        select(GroupMember, Role)
        .join(Role, Role.id == GroupMember.role_id)
        .where(GroupMember.group_id == group_id)
        .order_by(GroupMember.joined_after, Role.id)
    )
    if active:
        query = query.where(GroupMember.active.is_(True), Role.state != 'revoked')
    return list(session.execute(statement = query).tuples())


def shared_groups(*, session: Session, role_id: str) -> list[dict]:
    rows = session.scalars(
        statement = select(GroupRoom)
        .join(GroupMember, GroupMember.group_id == GroupRoom.id)
        .where(
            GroupMember.role_id == role_id,
            GroupMember.active.is_(True),
            GroupRoom.state != 'dissolved',
        )
        .order_by(GroupRoom.created_at)
    )
    return [{'id': room.id, 'title': room.title, 'state': room.state} for room in rows]


def model_roster(*, session: Session, room: GroupRoom, account_id: str) -> list[dict]:
    """只提供群内名称和稳定身份供模型使用。"""
    if room.shared:
        humans = shared_names(session = session, group_id = room.id)
    else:
        user = session.get(entity = Account, ident = account_id)
        humans = {user.id: room.user_nickname or user.nickname}
    return [{'id': key, 'name': name, 'kind': 'user'} for key, name in humans.items()] + [
        {
            'id': role.id,
            'name': member.nickname or role.config['nickname'],
            'kind': 'role',
        }
        for member, role in members(session = session, group_id = room.id)
    ]


def shared_names(*, session: Session, group_id: str) -> dict[str, str]:
    rows = session.execute(statement = select(Account.id, Account.nickname, SharedMember.nickname).join(
        SharedMember, SharedMember.account_id == Account.id,
    ).where(SharedMember.group_id == group_id, SharedMember.cutoff.is_(None)))
    return {identity: nickname or name for identity, name, nickname in rows}


def group_payload(*, session: Session, room: GroupRoom) -> dict:
    return {
        'id': room.id,
        'title': room.title,
        'state': room.state,
        'user_nickname': room.user_nickname,
        'allow_autonomy': room.allow_autonomy,
        'members': [
            {'role_id': member.role_id, 'nickname': member.nickname, 'active': member.active}
            for member, _ in members(session = session, group_id = room.id, active = False)
        ],
    }


def emit_group(*, session: Session, room: GroupRoom, account_id: str) -> dict:
    session.flush()
    return emit(
        session = session,
        account_id = account_id,
        kind = 'group.upsert',
        entity_id = room.id,
        payload = group_payload(session = session, room = room),
    )


def pause_tasks(*, session: Session, group_id: str, role_id: str | None = None) -> None:
    task = update(ReplyTask).where(
        ReplyTask.conversation_id == group_id,
        ReplyTask.status.in_(OPEN_REPLY_STATES),
    )
    if role_id:
        task = task.where(ReplyTask.role_id == role_id)
    session.execute(statement = task.values(status = 'paused'))
    cancel_wakes(session = session, conversation_id = group_id, role_id = role_id)


def enter(*, session: Session, room: GroupRoom, role_id: str, sequence: int) -> None:
    member = session.get(entity = GroupMember, ident = (room.id, role_id))
    if member is None:
        session.add(instance = GroupMember(group_id = room.id, role_id = role_id, joined_after = sequence))
    elif not member.active:
        member.active = True
        member.history_until = None
        member.history_at = None
        member.history_title = member.history_state = None
        member.joined_after = sequence
        member.silent_until = member.last_spoke = 0
        member.waiting = False
    else:
        return
    invalidate_memory(session = session, role = session.get(entity = Role, ident = role_id))


def leave(*, session: Session, member: GroupMember, sequence: int) -> None:
    """离开与冻结在同一事务，重入仅开放历史，旧输入归属不复活。"""
    member.active = False
    member.failed_task_id = None
    member.history_until = sequence
    member.history_at = datetime.now(tz = UTC).isoformat()
    room = session.get(entity = GroupRoom, ident = member.group_id)
    member.history_title = room.title
    member.history_state = 'dissolved' if room.state == 'dissolved' else 'left'
    invalidate_memory(session = session, role = session.get(entity = Role, ident = member.role_id))
    if sequence and session.get(entity = GroupBoundary, ident = (member.group_id, sequence)) is None:
        session.add(instance = GroupBoundary(group_id = member.group_id, seq = sequence))
        session.flush()
    pause_tasks(session = session, group_id = member.group_id, role_id = member.role_id)
    session.execute(
        statement = update(GroupInput)
        .where(
            GroupInput.group_id == member.group_id,
            GroupInput.role_id == member.role_id,
            GroupInput.handled_by.is_(None),
        )
        .values(handled_by = 'closed')
    )


def remove_revoked(*, session: Session, role: Role, chat: 'ChatStore') -> None:
    """注销角色时更新它参与的个人群及受影响的会话摘要。"""
    for member in list(
        session.scalars(
            statement = select(GroupMember).join(
                Conversation, Conversation.id == GroupMember.group_id,
            ).where(
                GroupMember.role_id == role.id, GroupMember.active.is_(True),
                Conversation.kind == ConversationKind.GROUP,
            )
        )
    ):
        room = session.get(entity = GroupRoom, ident = member.group_id)
        had_failure = member.failed_task_id is not None
        leave(
            session = session,
            member = member,
            sequence = last_sequence(session = session, group_id = room.id),
        )
        emit_group(session = session, room = room, account_id = role.account_id)
        if had_failure:
            chat.emit_conversation(session = session, conversation_id = room.id)


class Groups:
    """只有拥有会话的用户可以调整群资料与成员。"""

    def __init__(self, *, chat: 'ChatStore', settings: Settings, activity: ActivitySchedule):
        self.chat = chat
        self.database = chat.database
        self.settings = settings
        self.activity = activity

    def _room(self, *, session: Session, account_id: str, group_id: str) -> GroupRoom:
        room = session.scalar(
            statement = select(GroupRoom)
            .join(Conversation, Conversation.id == GroupRoom.id)
            .where(GroupRoom.id == group_id, Conversation.account_id == account_id,
                   Conversation.kind == ConversationKind.GROUP)
        )
        if room is None or room.state == 'dissolved':
            raise AccountError(message = '群聊不存在', status = 404)
        return room

    def _available(self, *, session: Session, account_id: str, role_ids: set[str]) -> None:
        if len(role_ids) > self.settings.groups.max_members:
            raise AccountError(message = '已达到群成员上限')
        actual = set(
            session.scalars(
                statement = select(Role.id).where(
                    Role.account_id == account_id, Role.id.in_(role_ids), Role.state != 'revoked'
                )
            )
        )
        if actual != role_ids:
            raise AccountError(message = '部分角色不可加入此群')

    def create(
        self, *, account_id: str, title: str, role_ids: set[str], group_id: str | None = None
    ) -> dict:
        """按首次提交创建群和成员，原样重试返回同一个群。"""
        group_id = group_id or str(uuid4())
        fingerprint = creation_fingerprint(content = {'title': title, 'roles': sorted(role_ids)})
        with self.database.session(write = True) as session:
            conversation = session.get(entity = Conversation, ident = group_id)
            if conversation is not None:
                room = (
                    session.get(entity = GroupRoom, ident = group_id)
                    if conversation.account_id == account_id and conversation.kind == ConversationKind.GROUP
                    else None
                )
                if room is None or room.state == 'dissolved':
                    raise AccountError(message = '群聊标识已使用', status = 409)
                check_creation_content(
                    saved = room.creation_fingerprint,
                    requested = fingerprint,
                    edit_location = '群聊列表',
                )
                return current_projection(
                    session = session, account_id = account_id, kind = SyncKind.GROUP, entity_id = group_id,
                )
            self._available(session = session, account_id = account_id, role_ids = role_ids)
            session.add(instance = Conversation(id = group_id, account_id = account_id, kind = ConversationKind.GROUP))
            session.flush()
            room = GroupRoom(
                id = group_id,
                title = title,
                creation_fingerprint = fingerprint,
                created_at = datetime.now(tz = UTC).isoformat(),
            )
            session.add(instance = room)
            session.flush()
            for role_id in sorted(role_ids):
                enter(session = session, room = room, role_id = role_id, sequence = 0)
            value = emit_group(session = session, room = room, account_id = account_id)
            self.chat.emit_conversation(session = session, conversation_id = group_id)
            return value

    def get(self, *, account_id: str, group_id: str) -> dict:
        with self.database.session() as session:
            self._room(session = session, account_id = account_id, group_id = group_id)
            return current_projection(
                session = session, account_id = account_id, kind = SyncKind.GROUP, entity_id = group_id,
            )

    def update(
        self,
        *,
        account_id: str,
        group_id: str,
        title: str | None,
        user_nickname: str | None,
        allow_autonomy: bool | None
    ) -> dict:
        with self.database.session(write = True) as session:
            room = self._room(session = session, account_id = account_id, group_id = group_id)
            if title is not None:
                room.title = title
            if user_nickname is not None and room.user_nickname != user_nickname:
                room.user_nickname = user_nickname
                self._name(
                    session = session, group_id = group_id, person = account_id, name = user_nickname
                )
            if allow_autonomy is not None and room.allow_autonomy != allow_autonomy:
                room.allow_autonomy = allow_autonomy
                self.activity.group_autonomy_changed(
                    session = session, group_id = room.id, enabled = allow_autonomy,
                )
            return emit_group(session = session, room = room, account_id = account_id)

    def update_members(
        self, *, account_id: str, group_id: str, add_role_ids: set[str], remove_role_ids: set[str],
    ) -> dict:
        """把本次加入和移除合并到事务内的个人群成员名单。"""
        with self.database.session(write = True) as session:
            room = self._room(session = session, account_id = account_id, group_id = group_id)
            if add_role_ids & remove_role_ids:
                raise AccountError(message = '同一角色只能加入或移除一次')
            active = {
                member.role_id: member for member, _ in members(session = session, group_id = group_id)
            }
            role_ids = (active.keys() - remove_role_ids) | add_role_ids
            added = role_ids - active.keys()
            removed = [active[role_id] for role_id in sorted(active.keys() - role_ids)]
            if not added and not removed:
                return current_projection(
                    session = session, account_id = account_id, kind = SyncKind.GROUP, entity_id = group_id,
                )

            self._available(session = session, account_id = account_id, role_ids = role_ids)
            sequence = last_sequence(session = session, group_id = group_id)
            cleared_failure = any(member.failed_task_id is not None for member in removed)
            with freeze_on_loss(session = session, account_id = account_id):
                for member in removed:
                    leave(session = session, member = member, sequence = sequence)
                for role_id in sorted(added):
                    enter(session = session, room = room, role_id = role_id, sequence = sequence)
            value = emit_group(session = session, room = room, account_id = account_id)
            if cleared_failure:
                self.chat.emit_conversation(session = session, conversation_id = group_id)
            return value

    def nickname(self, *, account_id: str, group_id: str, role_id: str, nickname: str) -> dict:
        with self.database.session(write = True) as session:
            room = self._room(session = session, account_id = account_id, group_id = group_id)
            member = session.get(entity = GroupMember, ident = (group_id, role_id))
            if member is None or not member.active:
                raise AccountError(message = '该角色不在群中', status = 404)
            if member.nickname != nickname:
                member.nickname = nickname
                self._name(session = session, group_id = group_id, person = role_id, name = nickname)
            return emit_group(session = session, room = room, account_id = account_id)

    def _name(self, *, session: Session, group_id: str, person: str, name: str) -> None:
        if name:
            session.add(
                instance = GroupName(
                    group_id = group_id,
                    sender_id = person,
                    name = name,
                    recorded_at = datetime.now(tz = UTC).isoformat(),
                    after_seq = last_sequence(session = session, group_id = group_id),
                )
            )

    def confirmation(self, *, account_id: str, group_id: str) -> dict:
        with self.database.session(write = True) as session:
            room = self._room(session = session, account_id = account_id, group_id = group_id)
            wait = self.settings.chat.revocation_wait_seconds
            room.confirmation_id = str(uuid4())
            room.confirmation_after = time.time() + wait
            return {'confirmation_id': room.confirmation_id, 'wait_seconds': wait}

    def state(
        self, *, account_id: str, group_id: str, state: str, confirmation_id: str | None = None
    ) -> dict:
        with self.database.session(write = True) as session:
            room = self._room(session = session, account_id = account_id, group_id = group_id)
            if state == 'dissolved':
                if confirmation_id != room.confirmation_id or time.time() < room.confirmation_after:
                    raise AccountError(message = '请完成解散确认', status = 409)
                with freeze_on_loss(session = session, account_id = account_id):
                    sequence = last_sequence(session = session, group_id = group_id)
                    room.state = state
                    for member, _ in members(session = session, group_id = group_id):
                        leave(session = session, member = member, sequence = sequence)
                    pause_tasks(session = session, group_id = group_id)
                    room.confirmation_id = room.confirmation_after = None
            elif state == 'inactive':
                pause_tasks(session = session, group_id = group_id)
                room.activity_after_seq = last_sequence(session = session, group_id = group_id)
                session.execute(statement = update(GroupInput).where(
                    GroupInput.group_id == group_id,
                    GroupInput.handled_by.is_(None),
                    GroupInput.message_id.in_(select(Message.id).where(
                        Message.conversation_id == group_id, Message.sender_kind == 'role',
                    )),
                ).values(handled_by = 'closed'))
                room.state = state
            elif state == 'active':
                from aichat.modules.groups.routing import ensure_group_task

                room.state = state
                for member, _ in members(session = session, group_id = group_id):
                    ensure_group_task(session = session, group_id = group_id, role_id = member.role_id)
            value = emit_group(session = session, room = room, account_id = account_id)
            self.chat.emit_conversation(session = session, conversation_id = group_id)
            return value
