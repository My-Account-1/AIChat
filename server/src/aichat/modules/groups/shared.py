"""真人共享群的邀请、成员管理及只读历史生命周期。"""

import time
from collections.abc import Sequence
from contextlib import ExitStack
from uuid import uuid4

from sqlalchemy import or_, select
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.modules.activity.schedule import ActivitySchedule, cancel_wakes
from aichat.modules.chat.access import (
    check_shared_generation, require_active_shared, require_shared_member, shared_roster,
)
from aichat.modules.chat.conversations import ChatStore, now_text
from aichat.modules.creation import check_creation_content, creation_fingerprint
from aichat.modules.groups.inputs import revoke_direct_inputs
from aichat.modules.groups.relations import enter, last_sequence, leave, members
from aichat.modules.memory.scope import invalidate_memory
from aichat.modules.moments.access import freeze_on_loss
from aichat.modules.sync import emit
from aichat.storage.contacts import DirectContact
from aichat.storage.groups import GroupMember, GroupName, GroupRoom
from aichat.storage.shared_groups import SharedAvatar, SharedInvitation, SharedMember, SharedRoom, SharedRosterSnapshot
from aichat.storage.tables import Conversation, ConversationKind, Role


class SharedGroups:
    """一次写事务完成群状态、成员授权、归档和相应账号投影。"""

    def __init__(
        self, *, chat: ChatStore, confirmation_seconds: float, max_roles: int, activity: ActivitySchedule,
    ) -> None:
        self.chat = chat
        self.database = chat.database
        self.confirmation_seconds = confirmation_seconds
        self.max_roles = max_roles
        self.activity = activity

    def _access(self, *, session: Session, group_id: str, account_id: str) -> tuple[SharedRoom, SharedMember]:
        member = require_shared_member(session = session, group_id = group_id, account_id = account_id)
        return session.get(entity = SharedRoom, ident = group_id), member

    def _owner(self, *, room: SharedRoom, member: SharedMember) -> None:
        require_active_shared(member)
        if room.owner_id != member.account_id:
            raise AccountError(message = '此操作由群主处理', status = 403)

    def _roster(self, *, session: Session, group_id: str, active):
        people = [
            {
                'id': account.id,
                'username': account.username,
                'nickname': account.nickname,
                'avatar_id': account.avatar_id,
                'group_nickname': member.nickname,
                'membership_id': member.membership_id,
                'kind': 'user',
            }
            for member, account in active
        ]
        settings = {}
        for member, role in members(session = session, group_id = group_id):
            people.append({
                'id': role.id, 'kind': 'role', 'creator_id': role.account_id,
                'username': '', 'nickname': role.config['nickname'],
                'avatar_id': role.avatar_id, 'group_nickname': member.nickname,
                'membership_id': member.membership_id,
            })
            settings.setdefault(role.account_id, {})[role.id] = {
                'allow_direct': member.allow_direct, 'allow_autonomy': member.allow_autonomy,
                'allow_personal_memory': member.allow_personal_memory,
            }
        return people, settings

    def _metadata(self, *, room: SharedRoom, member: SharedMember) -> dict:
        return {
            'id': room.id, 'title': room.group.title, 'owner_id': room.owner_id,
            'membership_id': member.membership_id, 'joined_seq': member.joined_seq,
            'cutoff': None, 'state': 'active', 'revision': room.revision,
        }

    def _current(self, *, session: Session, room: SharedRoom, member: SharedMember) -> dict:
        if member.archive is not None:
            return self._archive_view(session = session, member = member)
        active = shared_roster(session = session, group_id = room.id)
        roster, settings = self._roster(session = session, group_id = room.id, active = active)
        return self._projection(room = room, member = member, roster = roster, settings = settings)

    def _projection(self, *, room: SharedRoom, member: SharedMember, roster: list[dict], settings: dict) -> dict:
        return self._metadata(room = room, member = member) | {
            'members': roster, 'role_settings': settings.get(member.account_id, {}),
            'allow_autonomy': room.group.allow_autonomy,
            'remaining_roles': max(0, self.max_roles - sum(person['kind'] == 'role' for person in roster)),
        }

    def _archive_view(self, *, session: Session, member: SharedMember) -> dict:
        snapshot = session.get(entity = SharedRosterSnapshot, ident = member.archive['roster_id'])
        return {key: value for key, value in member.archive.items() if key != 'roster_id'} | {'members': snapshot.members}

    def _snapshot(self, *, session: Session, group_id: str, active) -> str:
        identity = str(uuid4())
        roster, _ = self._roster(session = session, group_id = group_id, active = active)
        session.add(instance = SharedRosterSnapshot(
            id = identity, members = roster,
        ))
        return identity

    def avatar(self, *, account_id: str, group_id: str, avatar_id: str) -> dict:
        """当前名单和归档名单分别授权各自引用的头像。"""
        with self.database.session() as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            view = self._current(session = session, room = room, member = member)
            if not any(person['avatar_id'] == avatar_id for person in view['members']):
                raise AccountError(message = '头像不存在', status = 404)
            return {'avatar': session.get(entity = SharedAvatar, ident = avatar_id).data}

    def _publish(
        self, *, session: Session, room: SharedRoom, closed: Sequence[SharedMember] = (),
        summaries: bool = False, only: SharedMember | None = None,
    ) -> list[str]:
        room.revision += 1
        active = shared_roster(session = session, group_id = room.id)
        roster, settings = self._roster(session = session, group_id = room.id, active = active)
        recipients = [only] if only is not None else [member for member, _ in active] + list(closed)
        for member in recipients:
            value = (
                self._archive_view(session = session, member = member) if member.archive is not None
                else self._projection(room = room, member = member, roster = roster, settings = settings)
            )
            emit(
                session = session, account_id = member.account_id, kind = 'shared_group.upsert',
                entity_id = room.id, payload = value,
            )
            if summaries:
                self.chat.shared_summary(session = session, room = room, member = member)

    def _join(self, *, session: Session, room: SharedRoom, account_id: str, sequence: int) -> None:
        member = session.get(entity = SharedMember, ident = (room.id, account_id))
        if member is None:
            session.add(instance = SharedMember(
                group_id = room.id, account_id = account_id, membership_id = str(uuid4()),
                joined_seq = sequence, read_seq = sequence,
            ))
        elif member.cutoff is not None:
            member.membership_id = str(uuid4())
            member.joined_seq = sequence
            member.read_seq = sequence
            member.unread = 0
            member.cutoff = None
            member.archive = None

    def _invite(
        self, *, session: Session, room: SharedRoom, account_id: str, friend_ids: set[str],
    ) -> None:
        friends = {
            relation.other(account_id = account_id)
            for relation in session.scalars(statement = select(DirectContact).where(
                DirectContact.active.is_(True),
                or_(
                    (DirectContact.first_id == account_id) & DirectContact.second_id.in_(friend_ids),
                    (DirectContact.second_id == account_id) & DirectContact.first_id.in_(friend_ids),
                ),
            ))
        }
        if friends != friend_ids:
            raise AccountError(message = '只能邀请自己的真人好友', status = 403)
        sequence = last_sequence(session = session, group_id = room.id)
        for friend_id in sorted(friend_ids):
            self._join(session = session, room = room, account_id = friend_id, sequence = sequence)

    def _freeze(
        self, *, room: SharedRoom, member: SharedMember, roster_id: str, sequence: int, reason: str,
    ) -> None:
        member.archive = self._metadata(room = room, member = member) | {
            'cutoff': sequence, 'state': reason, 'revision': room.revision + 1, 'roster_id': roster_id,
        }
        member.cutoff = sequence

    def _record_name(self, *, session: Session, room: SharedRoom, identity: str, nickname: str) -> None:
        if nickname:
            session.add(instance = GroupName(
                group_id = room.id, sender_id = identity, name = nickname,
                recorded_at = now_text(), after_seq = last_sequence(session = session, group_id = room.id),
            ))

    def _add_roles(self, *, session: Session, room: SharedRoom, account_id: str, role_ids: set[str]) -> None:
        if not role_ids:
            return
        available = set(session.scalars(statement = select(Role.id).where(
            Role.id.in_(role_ids), Role.account_id == account_id, Role.state != 'revoked',
        )))
        if available != role_ids:
            raise AccountError(message = '只能添加自己创建的角色', status = 403)
        active = {member.role_id for member, _ in members(session = session, group_id = room.id)}
        if len(active | role_ids) > self.max_roles:
            raise AccountError(message = '已达到群角色上限')
        sequence = last_sequence(session = session, group_id = room.id)
        with freeze_on_loss(session = session, account_id = account_id):
            for role_id in sorted(role_ids - active):
                enter(session = session, room = room.group, role_id = role_id, sequence = sequence)
                member = session.get(entity = GroupMember, ident = (room.id, role_id))
                member.membership_id = str(uuid4())
                member.allow_direct = member.allow_autonomy = True
                member.allow_personal_memory = False

    def add_roles(
        self, *, account_id: str, group_id: str, membership_id: str, role_ids: set[str],
    ) -> dict:
        with self.database.session(write = True) as session:
            room, actor = self._access(session = session, group_id = group_id, account_id = account_id)
            require_active_shared(actor)
            check_shared_generation(member = actor, membership_id = membership_id)
            self._add_roles(session = session, room = room, account_id = account_id, role_ids = role_ids)
            self._publish(session = session, room = room)
            return self._current(session = session, room = room, member = actor)

    def manage_role(
        self, *, account_id: str, group_id: str, role_id: str, membership_id: str, actor_membership_id: str,
        remove: bool = False, nickname: str | None = None, allow_direct: bool | None = None,
        allow_autonomy: bool | None = None, allow_personal_memory: bool | None = None,
    ) -> dict:
        with self.database.session(write = True) as session:
            room, actor = self._access(session = session, group_id = group_id, account_id = account_id)
            check_shared_generation(member = actor, membership_id = actor_membership_id)
            require_active_shared(actor)
            row = session.get(entity = GroupMember, ident = (group_id, role_id))
            if row is None or not row.active:
                raise AccountError(message = '该角色不在群中', status = 404)
            role = session.get(entity = Role, ident = role_id)
            if role.account_id != account_id and (not remove or room.owner_id != account_id):
                raise AccountError(message = '此操作由角色创建者处理', status = 403)
            if row.membership_id != membership_id:
                raise AccountError(message = '群成员关系已更新', status = 409)
            if remove:
                with freeze_on_loss(session = session, account_id = role.account_id):
                    leave(
                        session = session, member = row,
                        sequence = last_sequence(session = session, group_id = group_id),
                    )
            else:
                if nickname is not None and row.nickname != nickname:
                    row.nickname = nickname
                    self._record_name(session = session, room = room, identity = role_id, nickname = nickname)
                if allow_direct is not None and row.allow_direct != allow_direct:
                    row.allow_direct = allow_direct
                    if not allow_direct:
                        revoke_direct_inputs(
                            session = session,
                            group_id = group_id,
                            role_id = role_id,
                            creator_id = role.account_id,
                        )
                if allow_personal_memory is not None:
                    if row.allow_personal_memory != allow_personal_memory:
                        invalidate_memory(session = session, role = role)
                    row.allow_personal_memory = allow_personal_memory
                if allow_autonomy is not None and row.allow_autonomy != allow_autonomy:
                    row.allow_autonomy = allow_autonomy
                    self.activity.group_autonomy_changed(
                        session = session, group_id = group_id, role_id = role_id, enabled = allow_autonomy,
                    )
            self._publish(
                session = session, room = room, summaries = remove,
                only = actor if not remove and nickname is None else None,
            )
            return self._current(session = session, room = room, member = actor)

    def role_changed(self, *, session: Session, role: Role) -> None:
        """角色资料变更和注销与群投影一同提交。"""
        rows = list(session.execute(statement = select(SharedRoom, GroupMember).join(
            GroupMember, GroupMember.group_id == SharedRoom.id,
        ).where(GroupMember.role_id == role.id, GroupMember.active.is_(True))).tuples())
        for room, row in rows:
            revoked = role.state == 'revoked'
            if revoked:
                leave(session = session, member = row, sequence = last_sequence(session = session, group_id = room.id))
            self._publish(session = session, room = room, summaries = revoked)

    def create(
        self, *, account_id: str, group_id: str, title: str, friend_ids: set[str],
        role_ids: set[str] = frozenset(),
    ) -> dict:
        """同一创建标识只添加首次提交的真人和角色。"""
        fingerprint = creation_fingerprint(content = {
            'title': title,
            'friends': sorted(friend_ids),
            'roles': sorted(role_ids),
        })
        with self.database.session(write = True) as session:
            room = session.get(entity = SharedRoom, ident = group_id)
            if room is not None and room.creator_id == account_id:
                check_creation_content(
                    saved = room.group.creation_fingerprint,
                    requested = fingerprint,
                    edit_location = '群聊列表',
                )
                member = session.get(entity = SharedMember, ident = (group_id, account_id))
                return self._current(session = session, room = room, member = member)
            if session.get(entity = Conversation, ident = group_id) is not None:
                raise AccountError(message = '群聊标识已使用', status = 409)
            session.add(instance = Conversation(id = group_id, account_id = account_id, kind = ConversationKind.SHARED))
            session.flush()
            group = GroupRoom(
                id = group_id,
                title = title,
                creation_fingerprint = fingerprint,
                created_at = now_text(),
            )
            session.add(instance = group)
            session.flush()
            room = SharedRoom(
                id = group_id, creator_id = account_id, owner_id = account_id,
                group = group,
            )
            session.add(instance = room)
            session.flush()
            self._join(session = session, room = room, account_id = account_id, sequence = 0)
            if friend_ids:
                self._invite(session = session, room = room, account_id = account_id, friend_ids = friend_ids)
            self._add_roles(session = session, room = room, account_id = account_id, role_ids = role_ids)
            self._publish(session = session, room = room, summaries = True)
            member = session.get(entity = SharedMember, ident = (group_id, account_id))
            return self._current(session = session, room = room, member = member)

    def get(self, *, account_id: str, group_id: str) -> dict:
        with self.database.session() as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            return self._current(session = session, room = room, member = member)

    def invite(
        self, *, account_id: str, group_id: str, invitation_id: str, friend_ids: set[str],
        membership_id: str,
    ) -> dict:
        with self.database.session(write = True) as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            receipt = session.get(entity = SharedInvitation, ident = (group_id, invitation_id))
            if receipt is not None:
                if receipt.account_id != account_id or set(receipt.invitees) != friend_ids:
                    raise AccountError(message = '邀请标识已使用', status = 409)
                return self._current(session = session, room = room, member = member)
            require_active_shared(member)
            check_shared_generation(member = member, membership_id = membership_id)
            self._invite(session = session, room = room, account_id = account_id, friend_ids = friend_ids)
            session.add(instance = SharedInvitation(
                group_id = group_id, id = invitation_id, account_id = account_id, invitees = sorted(friend_ids),
            ))
            self._publish(session = session, room = room, summaries = True)
            return self._current(session = session, room = room, member = member)

    def edit(
        self, *, account_id: str, group_id: str, membership_id: str,
        title: str | None, nickname: str | None, allow_autonomy: bool | None = None,
    ) -> dict:
        with self.database.session(write = True) as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            require_active_shared(member)
            check_shared_generation(member = member, membership_id = membership_id)
            if title is not None:
                self._owner(room = room, member = member)
                room.group.title = title
            if nickname is not None:
                member.nickname = nickname
                self._record_name(session = session, room = room, identity = account_id, nickname = nickname)
            if allow_autonomy is not None:
                self._owner(room = room, member = member)
                if room.group.allow_autonomy != allow_autonomy:
                    room.group.allow_autonomy = allow_autonomy
                    self.activity.group_autonomy_changed(
                        session = session, group_id = group_id, enabled = allow_autonomy,
                    )
            self._publish(session = session, room = room)
            return self._current(session = session, room = room, member = member)

    def manage(
        self, *, account_id: str, group_id: str, target_id: str, membership_id: str,
        actor_membership_id: str, action: str,
    ) -> dict:
        """退群、移除及转让按目标的成员代次执行。"""
        with self.database.session(write = True) as session:
            room, actor = self._access(session = session, group_id = group_id, account_id = account_id)
            check_shared_generation(member = actor, membership_id = actor_membership_id)
            if action == 'leave':
                target = actor
                if actor.account_id == room.owner_id:
                    raise AccountError(message = '请先转让群主或解散群聊', status = 409)
            else:
                self._owner(room = room, member = actor)
                target = session.get(entity = SharedMember, ident = (group_id, target_id))
                if target is None or target.account_id == actor.account_id:
                    raise AccountError(message = '请选择其他群成员', status = 404)
            check_shared_generation(member = target, membership_id = membership_id)
            if target.cutoff is not None and action != 'transfer':
                return self._current(session = session, room = room, member = actor)
            require_active_shared(target)
            if action == 'transfer':
                room.owner_id = target.account_id
                room.confirmation_id = room.confirmation_after = None
                self._publish(session = session, room = room)
            else:
                active = shared_roster(session = session, group_id = room.id)
                sequence = last_sequence(session = session, group_id = group_id)
                self._freeze(
                    room = room, member = target,
                    roster_id = self._snapshot(session = session, group_id = group_id, active = active),
                    sequence = sequence,
                    reason = 'left' if action == 'leave' else 'removed',
                )
                with freeze_on_loss(session = session, account_id = target.account_id):
                    for row, role in members(session = session, group_id = group_id):
                        if role.account_id == target.account_id:
                            leave(session = session, member = row, sequence = sequence)
                self._publish(session = session, room = room, closed = [target], summaries = True)
            return self._current(session = session, room = room, member = actor)

    def confirmation(self, *, account_id: str, group_id: str) -> dict:
        with self.database.session(write = True) as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            self._owner(room = room, member = member)
            room.confirmation_id = str(uuid4())
            room.confirmation_after = time.time() + self.confirmation_seconds
            return {'confirmation_id': room.confirmation_id, 'wait_seconds': self.confirmation_seconds}

    def dissolve(self, *, account_id: str, group_id: str, confirmation_id: str) -> dict:
        with self.database.session(write = True) as session:
            room, owner = self._access(session = session, group_id = group_id, account_id = account_id)
            if room.group.state == 'dissolved' and room.owner_id == account_id and room.confirmation_id == confirmation_id:
                return self._current(session = session, room = room, member = owner)
            self._owner(room = room, member = owner)
            if room.confirmation_id != confirmation_id or time.time() < room.confirmation_after:
                raise AccountError(message = '请完成解散确认', status = 409)
            active = shared_roster(session = session, group_id = room.id)
            roster_id = self._snapshot(session = session, group_id = room.id, active = active)
            humans = [member for member, _ in active]
            sequence = last_sequence(session = session, group_id = room.id)
            roles = members(session = session, group_id = room.id)
            with ExitStack() as frozen:
                for creator in {role.account_id for _, role in roles}:
                    frozen.enter_context(freeze_on_loss(session = session, account_id = creator))
                room.group.state = 'dissolved'
                for row, _ in roles:
                    leave(session = session, member = row, sequence = sequence)
            cancel_wakes(session = session, conversation_id = room.id)
            for member in humans:
                self._freeze(room = room, member = member, roster_id = roster_id, sequence = sequence, reason = 'dissolved')
            self._publish(session = session, room = room, closed = humans, summaries = True)
            return self._current(session = session, room = room, member = owner)

    def profile_changed(self, *, session: Session, account_id: str) -> None:
        rooms = list(session.scalars(statement = select(SharedRoom).join(
            SharedMember, SharedMember.group_id == SharedRoom.id,
        ).where(SharedMember.account_id == account_id, SharedMember.cutoff.is_(None))))
        for room in rooms:
            self._publish(session = session, room = room)
