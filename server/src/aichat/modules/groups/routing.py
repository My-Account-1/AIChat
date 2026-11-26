"""群消息合并、候选抽样和明确事件。"""

import random
import time
from dataclasses import dataclass
from uuid import uuid4

from sqlalchemy import and_, func, select
from sqlalchemy.orm import Session

from aichat.config import GroupOptions
from aichat.modules.chat.messages import directed_targets, read_links
from aichat.modules.groups.inputs import (
    ACTIVE_ROLE,
    ACTIVE_USER,
    DIRECT,
    EXPLICIT_ONLY,
    PERIPHERAL,
    inbox,
)
from aichat.modules.groups.relations import members
from aichat.storage.database import Database
from aichat.storage.groups import GroupInput, GroupMember, GroupRoom
from aichat.storage.tables import OPEN_REPLY_STATES, Message, ReplyRound, ReplyTask, Role


def ensure_group_task(
    *, session: Session, group_id: str, role_id: str, reevaluate: bool = False,
) -> None:
    session.flush()
    if session.scalar(statement = inbox(group_id = group_id, role_id = role_id).limit(1)) is None:
        return
    existing = session.scalar(
        statement = select(ReplyTask).where(
            ReplyTask.conversation_id == group_id,
            ReplyTask.role_id == role_id,
            ReplyTask.status.in_(OPEN_REPLY_STATES),
        )
    )
    if existing is None:
        role = session.get(entity = Role, ident = role_id)
        session.add(
            instance = ReplyTask(
                id = str(uuid4()),
                account_id = role.account_id,
                role_id = role_id,
                conversation_id = group_id,
                created_at = time.time(),
                status = 'queued',
            )
        )
    elif reevaluate and existing.status == 'queued' and existing.config_snapshot is None:
        existing.claim_after = 0


@dataclass(frozen = True)
class Events:
    """本次读取的事件、明确指向及可触发新任务的消息。"""

    rows: list[Message]
    targets: dict[str, set[str]]
    eligible: list[Message]

    def points_to(self, *, row: Message, role: Role, allow_direct: bool) -> bool:
        return role.id in self.targets[row.id] and (allow_direct or row.sender_id == role.account_id)


def _usable(
    *, rows: list[Message], room: GroupRoom, member: GroupMember, recent_human: bool,
) -> list[Message]:
    allow_role_input = not room.shared or recent_human or (room.allow_autonomy and member.allow_autonomy)
    return [
        row for row in rows
        if row.seq > member.joined_after and row.sender_id != member.role_id
        and (allow_role_input or row.sender_kind == 'user')
    ]


class GroupRouter:
    """按组建批，仅为当前成员登记每个角色的处理机会。"""

    def __init__(self, *, database: Database, options: GroupOptions):
        self.database = database
        self.options = options

    def _events(
        self, *, session: Session, group_id: str, after: int, limit: int | None = 256
    ) -> Events:
        rows = list(
            session.scalars(
                statement = select(Message)
                .where(
                    Message.conversation_id == group_id,
                    Message.seq > after,
                )
                .order_by(Message.seq)
                .limit(limit)
            )
        )
        targets = directed_targets(session = session, links = read_links(session = session, rows = rows))
        last_user = session.scalar(
            statement = select(func.max(Message.received_at)).where(
                Message.conversation_id == group_id,
                Message.sender_kind == 'user',
                Message.seq <= after,
            )
        )
        eligible = []
        activity_after = session.get(entity = GroupRoom, ident = group_id).activity_after_seq
        active_members = members(session = session, group_id = group_id)
        autonomous = set(session.scalars(statement = select(Message.id)
            .join(ReplyRound, and_(
                ReplyRound.task_id == Message.task_id,
                ReplyRound.generation == Message.generation,
            ))
            .where(
                Message.id.in_([row.id for row in rows if row.task_id is not None]),
                ReplyRound.context['autonomous_scene'].as_string() == 'group',
            )))
        for row in rows:
            if row.sender_kind == 'user':
                last_user = row.received_at
                eligible.append(row)
                continue
            has_role_target = any(
                row.seq > member.joined_after
                and row.sender_id != role.id
                and role.id in targets[row.id]
                and member.allow_direct
                for member, role in active_members
            )
            if row.seq > activity_after and (has_role_target or (row.task_id and (
                row.id in autonomous or last_user is None
                or row.received_at - last_user > self.options.participation_seconds
            ))):
                eligible.append(row)
        return Events(rows = rows, targets = targets, eligible = eligible)

    def _deadline(self, *, rows: list[Message]) -> float:
        return min(
            rows[0].received_at + self.options.merge_max_seconds,
            rows[-1].received_at + self.options.quiet_seconds,
        )

    def _first_batch(self, *, rows: list[Message]) -> list[Message]:
        """积压期间已经静默结束的消息仍按原来的节奏分批。"""
        if not rows:
            return []
        end = 1
        limit = rows[0].received_at + self.options.merge_max_seconds
        while end < len(rows) and rows[end].received_at <= min(
            limit, rows[end - 1].received_at + self.options.quiet_seconds
        ):
            end += 1
        return rows[:end]

    def deadline(self, *, group_id: str) -> float:
        """重组沿用群合并窗口，普通角色发言不延长等待。"""
        with self.database.session() as session:
            room = session.get(entity = GroupRoom, ident = group_id)
            events = self._events(session = session, group_id = group_id, after = room.routed_seq)
            batch = self._first_batch(rows = events.eligible)
            return self._deadline(rows = batch) if batch else 0

    def interrupted(
        self, *, session: Session, group_id: str, role_id: str, after: int,
        seen: set[str], opening: bool,
    ) -> bool:
        """只由指向该角色的真实关系中断当前生成轮次。"""
        events = self._events(session = session, group_id = group_id, after = after, limit = None)
        role = session.get(entity = Role, ident = role_id)
        member = session.get(entity = GroupMember, ident = (group_id, role_id))
        room = session.get(entity = GroupRoom, ident = group_id)
        usable = _usable(
            rows = events.eligible,
            member = member,
            room = room,
            recent_human = room.shared and self._recent_human(session = session, room = room, now = time.time()),
        )
        return any(
            row.id not in seen
            and (opening or events.points_to(row = row, role = role, allow_direct = member.allow_direct))
            for row in usable
        )

    def unrouted_direct(
        self, *, session: Session, room: GroupRoom, role: Role, rows: list[Message],
    ) -> set[str]:
        """新增的明确指向留给收件箱，进入回复后才能随轮次一起结算。"""
        pending = [row for row in rows if row.seq > room.routed_seq]
        if not pending:
            return set()
        member = session.get(entity = GroupMember, ident = (room.id, role.id))
        usable = _usable(
            rows = pending,
            room = room,
            member = member,
            recent_human = room.shared and self._recent_human(session = session, room = room, now = time.time()),
        )
        targets = directed_targets(session = session, links = read_links(session = session, rows = usable))
        events = Events(rows = usable, targets = targets, eligible = usable)
        return {
            row.id for row in usable
            if events.points_to(row = row, role = role, allow_direct = member.allow_direct)
        }

    def _recent_human(self, *, session: Session, room: GroupRoom, now: float) -> bool:
        return session.scalar(statement = select(Message.id).where(
            Message.conversation_id == room.id, Message.sender_kind == 'user',
            Message.received_at > now - self.options.participation_seconds,
        ).limit(1)) is not None

    def route_due(self) -> None:
        with self.database.session() as session:
            groups = list(
                session.scalars(
                    statement = select(GroupRoom.id).where(
                        GroupRoom.state == 'active',
                        select(Message.seq)
                        .where(
                            Message.conversation_id == GroupRoom.id,
                            Message.seq > GroupRoom.routed_seq,
                        )
                        .correlate(GroupRoom)
                        .exists(),
                    )
                )
            )
        for group_id in groups:
            self.route(group_id = group_id)

    def route(self, *, group_id: str) -> None:
        with self.database.session(write = True) as session:
            room = session.get(entity = GroupRoom, ident = group_id)
            if room.state != 'active':
                return
            events = self._events(session = session, group_id = group_id, after = room.routed_seq)
            if not events.rows:
                return
            batch = self._first_batch(rows = events.eligible)
            if not batch:
                room.routed_seq = events.rows[-1].seq
                return
            now = time.time()
            if now < self._deadline(rows = batch):
                return
            recent_human = room.shared and self._recent_human(session = session, room = room, now = now)
            assigned = set()
            peripherals = []
            participants = []
            in_progress = set(
                session.scalars(
                    statement = select(ReplyTask.role_id).where(
                        ReplyTask.conversation_id == group_id,
                        ReplyTask.status.in_(OPEN_REPLY_STATES),
                    )
                )
            )
            for member, role in members(session = session, group_id = room.id):
                usable = _usable(
                    rows = batch, room = room, member = member, recent_human = recent_human,
                )
                explicit = [
                    row for row in usable
                    if events.points_to(row = row, role = role, allow_direct = member.allow_direct)
                ]
                priority = None
                if usable and member.silent_until <= now:
                    if (
                        role.id in in_progress
                        or member.waiting
                        or now - member.last_spoke <= self.options.participation_seconds
                    ):
                        priority = ACTIVE_USER if any(row.sender_kind == 'user' for row in usable) else ACTIVE_ROLE
                    else:
                        peripherals.append((role.id, usable, explicit))
                        continue
                if explicit or priority is not None:
                    participants.append((role.id, usable, explicit, priority))
            if peripherals:
                optional = sum(not explicit for _, _, explicit in peripherals)
                chance = min(1, self.options.expected_extra / max(1, optional))
                for role_id, usable, explicit in peripherals:
                    priority = PERIPHERAL if random.random() < chance else None
                    if explicit or priority is not None:
                        participants.append((role_id, usable, explicit, priority))
            for role_id, ordinary, explicit, priority in participants:
                direct = {row.id for row in explicit}
                rows = ordinary if priority is not None else explicit
                for row in rows:
                    rank = priority if priority is not None else EXPLICIT_ONLY
                    if row.id in direct:
                        rank += DIRECT
                    session.add(
                        instance = GroupInput(
                            group_id = group_id,
                            role_id = role_id,
                            message_id = row.id,
                            priority = rank,
                        ),
                    )
                assigned.add(role_id)
            room.routed_seq = batch[-1].seq
            for role_id in sorted(assigned):
                ensure_group_task(
                    session = session,
                    group_id = group_id,
                    role_id = role_id,
                    reevaluate = True,
                )
