"""真人共享群的邀请、成员管理及只读历史生命周期。"""

import time
from collections.abc import Sequence
from uuid import uuid4

from sqlalchemy import or_, select
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.modules.chat.access import shared_roster
from aichat.modules.chat.conversations import ChatStore, now_text
from aichat.modules.contacts import public_account
from aichat.modules.groups.relations import last_sequence
from aichat.modules.sync import emit
from aichat.storage.contacts import DirectContact
from aichat.storage.shared_groups import SharedInvitation, SharedMember, SharedRoom
from aichat.storage.tables import Conversation


class SharedGroups:
    """一次写事务完成群状态、成员授权、归档和相应账号投影。"""

    def __init__(self, *, chat: ChatStore, confirmation_seconds: float) -> None:
        self.chat = chat
        self.database = chat.database
        self.confirmation_seconds = confirmation_seconds

    def _access(self, *, session: Session, group_id: str, account_id: str) -> tuple[SharedRoom, SharedMember]:
        member = session.get(entity = SharedMember, ident = (group_id, account_id))
        if member is None:
            raise AccountError(message = '群聊不存在', status = 404)
        return session.get(entity = SharedRoom, ident = group_id), member

    def _active(self, member: SharedMember) -> None:
        if member.cutoff is not None:
            raise AccountError(message = '当前群聊为只读历史', status = 409)

    def _owner(self, *, room: SharedRoom, member: SharedMember) -> None:
        self._active(member)
        if room.owner_id != member.account_id:
            raise AccountError(message = '此操作由群主处理', status = 403)

    def _roster(self, *, session: Session, room: SharedRoom) -> list[dict]:
        return [
            public_account(account) | {'group_nickname': member.nickname, 'membership_id': member.membership_id}
            for member, account in shared_roster(session = session, group_id = room.id)
        ]

    def _view(self, *, room: SharedRoom, member: SharedMember, roster: list[dict]) -> dict:
        if member.archive is not None:
            return member.archive
        return {
            'id': room.id, 'title': room.title, 'owner_id': room.owner_id, 'members': roster,
            'membership_id': member.membership_id, 'joined_seq': member.joined_seq,
            'cutoff': None, 'state': 'active', 'revision': room.revision,
        }

    def _current(self, *, session: Session, room: SharedRoom, member: SharedMember) -> dict:
        roster = self._roster(session = session, room = room) if member.archive is None else []
        return self._view(room = room, member = member, roster = roster)

    def _publish(
        self, *, session: Session, room: SharedRoom, closed: Sequence[SharedMember] = (),
        summaries: bool = False,
    ) -> list[str]:
        room.revision += 1
        active = shared_roster(session = session, group_id = room.id)
        roster = [
            public_account(account) | {'group_nickname': member.nickname, 'membership_id': member.membership_id}
            for member, account in active
        ]
        recipients = [member for member, _ in active] + list(closed)
        for member in recipients:
            emit(
                session = session, account_id = member.account_id, kind = 'shared_group.upsert',
                entity_id = room.id, payload = self._view(room = room, member = member, roster = roster),
            )
            if summaries:
                self.chat.shared_summary(session = session, room = room, member = member)
        return [member.account_id for member in recipients]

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
        self, *, room: SharedRoom, member: SharedMember, roster: list[dict], sequence: int, reason: str,
    ) -> None:
        member.archive = self._view(room = room, member = member, roster = roster) | {
            'cutoff': sequence, 'state': reason, 'revision': room.revision + 1,
        }
        member.cutoff = sequence

    def create(
        self, *, account_id: str, group_id: str, title: str, friend_ids: set[str],
    ) -> tuple[dict, list[str]]:
        with self.database.session(write = True) as session:
            room = session.get(entity = SharedRoom, ident = group_id)
            if room is not None and room.creator_id == account_id:
                member = session.get(entity = SharedMember, ident = (group_id, account_id))
                return self._current(session = session, room = room, member = member), []
            if session.get(entity = Conversation, ident = group_id) is not None:
                raise AccountError(message = '群聊标识已使用', status = 409)
            session.add(instance = Conversation(id = group_id, account_id = account_id))
            session.flush()
            room = SharedRoom(
                id = group_id, creator_id = account_id, owner_id = account_id,
                title = title, created_at = now_text(),
            )
            session.add(instance = room)
            session.flush()
            self._join(session = session, room = room, account_id = account_id, sequence = 0)
            if friend_ids:
                self._invite(session = session, room = room, account_id = account_id, friend_ids = friend_ids)
            recipients = self._publish(session = session, room = room, summaries = True)
            member = session.get(entity = SharedMember, ident = (group_id, account_id))
            return self._current(session = session, room = room, member = member), recipients

    def get(self, *, account_id: str, group_id: str) -> dict:
        with self.database.session() as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            return self._current(session = session, room = room, member = member)

    def invite(
        self, *, account_id: str, group_id: str, invitation_id: str, friend_ids: set[str],
    ) -> tuple[dict, list[str]]:
        with self.database.session(write = True) as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            receipt = session.get(entity = SharedInvitation, ident = (group_id, invitation_id))
            if receipt is not None:
                if receipt.account_id != account_id or set(receipt.invitees) != friend_ids:
                    raise AccountError(message = '邀请标识已使用', status = 409)
                return self._current(session = session, room = room, member = member), []
            self._active(member)
            self._invite(session = session, room = room, account_id = account_id, friend_ids = friend_ids)
            session.add(instance = SharedInvitation(
                group_id = group_id, id = invitation_id, account_id = account_id, invitees = sorted(friend_ids),
            ))
            recipients = self._publish(session = session, room = room, summaries = True)
            return self._current(session = session, room = room, member = member), recipients

    def edit(
        self, *, account_id: str, group_id: str, membership_id: str,
        title: str | None, nickname: str | None,
    ) -> tuple[dict, list[str]]:
        with self.database.session(write = True) as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            self._active(member)
            if member.membership_id != membership_id:
                raise AccountError(message = '群成员关系已更新', status = 409)
            if title is not None:
                self._owner(room = room, member = member)
                room.title = title
            if nickname is not None:
                member.nickname = nickname
            recipients = self._publish(session = session, room = room)
            return self._current(session = session, room = room, member = member), recipients

    def manage(
        self, *, account_id: str, group_id: str, target_id: str, membership_id: str, action: str,
    ) -> tuple[dict, list[str]]:
        """退群、移除及转让按目标的成员代次执行。"""
        with self.database.session(write = True) as session:
            room, actor = self._access(session = session, group_id = group_id, account_id = account_id)
            if action == 'leave':
                target = actor
                if actor.account_id == room.owner_id:
                    raise AccountError(message = '请先转让群主或解散群聊', status = 409)
            else:
                self._owner(room = room, member = actor)
                target = session.get(entity = SharedMember, ident = (group_id, target_id))
                if target is None or target.account_id == actor.account_id:
                    raise AccountError(message = '请选择其他群成员', status = 404)
            if target.membership_id != membership_id:
                raise AccountError(message = '群成员关系已更新', status = 409)
            if target.cutoff is not None and action != 'transfer':
                return self._current(session = session, room = room, member = actor), []
            self._active(target)
            if action == 'transfer':
                room.owner_id = target.account_id
                room.confirmation_id = room.confirmation_after = None
                recipients = self._publish(session = session, room = room)
            else:
                self._freeze(
                    room = room, member = target, roster = self._roster(session = session, room = room),
                    sequence = last_sequence(session = session, group_id = group_id),
                    reason = 'left' if action == 'leave' else 'removed',
                )
                recipients = self._publish(session = session, room = room, closed = [target], summaries = True)
            return self._current(session = session, room = room, member = actor), recipients

    def confirmation(self, *, account_id: str, group_id: str) -> dict:
        with self.database.session(write = True) as session:
            room, member = self._access(session = session, group_id = group_id, account_id = account_id)
            self._owner(room = room, member = member)
            room.confirmation_id = str(uuid4())
            room.confirmation_after = time.time() + self.confirmation_seconds
            return {'confirmation_id': room.confirmation_id, 'wait_seconds': self.confirmation_seconds}

    def dissolve(self, *, account_id: str, group_id: str, confirmation_id: str) -> tuple[dict, list[str]]:
        with self.database.session(write = True) as session:
            room, owner = self._access(session = session, group_id = group_id, account_id = account_id)
            if room.dissolved_at and room.owner_id == account_id and room.confirmation_id == confirmation_id:
                return self._current(session = session, room = room, member = owner), []
            self._owner(room = room, member = owner)
            if room.confirmation_id != confirmation_id or time.time() < room.confirmation_after:
                raise AccountError(message = '请完成解散确认', status = 409)
            roster = self._roster(session = session, room = room)
            members = [member for member, _ in shared_roster(session = session, group_id = room.id)]
            sequence = last_sequence(session = session, group_id = room.id)
            room.dissolved_at = now_text()
            for member in members:
                self._freeze(room = room, member = member, roster = roster, sequence = sequence, reason = 'dissolved')
            recipients = self._publish(session = session, room = room, closed = members, summaries = True)
            return self._current(session = session, room = room, member = owner), recipients

    def profile_changed(self, *, session: Session, account_id: str) -> list[str]:
        rooms = list(session.scalars(statement = select(SharedRoom).join(
            SharedMember, SharedMember.group_id == SharedRoom.id,
        ).where(SharedMember.account_id == account_id, SharedMember.cutoff.is_(None))))
        return [person for room in rooms for person in self._publish(session = session, room = room)]
