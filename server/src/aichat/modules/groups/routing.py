"""用户参与期间的群消息合并、候选抽样和明确事件。"""

import random
import time
from dataclasses import dataclass
from uuid import uuid4

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session

from aichat.config import GroupOptions
from aichat.modules.chat.messages import directed_targets, read_links
from aichat.modules.groups.relations import members
from aichat.storage.database import Database
from aichat.storage.groups import GroupInput, GroupRoom
from aichat.storage.tables import OPEN_REPLY_STATES, Conversation, Message, ReplyTask


def inbox(*, group_id: str, role_id: str):
    return (
        select(Message)
        .join(GroupInput, GroupInput.message_id == Message.id)
        .where(
            GroupInput.group_id == group_id,
            GroupInput.role_id == role_id,
            GroupInput.handled_by.is_(None),
        )
    )


def ensure_group_task(*, session: Session, group_id: str, role_id: str) -> None:
    session.flush()
    if session.scalar(statement = inbox(group_id = group_id, role_id = role_id).limit(1)) is None:
        return
    existing = session.scalar(
        statement = select(ReplyTask.id).where(
            ReplyTask.conversation_id == group_id,
            ReplyTask.role_id == role_id,
            ReplyTask.status.in_(OPEN_REPLY_STATES),
        )
    )
    if existing is None:
        conversation = session.get(entity = Conversation, ident = group_id)
        session.add(
            instance = ReplyTask(
                id = str(uuid4()),
                account_id = conversation.account_id,
                role_id = role_id,
                conversation_id = group_id,
                created_at = time.time(),
                status = 'queued',
            )
        )


def user_recent(*, session: Session, group_id: str, now: float, window: float) -> bool:
    latest = session.scalar(
        statement = select(func.max(Message.received_at)).where(
            Message.conversation_id == group_id,
            Message.sender_kind == 'user',
        )
    )
    return latest is not None and now - latest <= window


@dataclass(frozen = True)
class Events:
    """本次读取的用户事件和 AI 明确事件，普通 AI 消息只提供背景。"""

    rows: list[Message]
    targets: dict[str, set[str]]
    eligible: list[Message]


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
        for row in rows:
            if row.sender_kind == 'user':
                last_user = row.received_at
                eligible.append(row)
            elif (
                targets[row.id]
                and last_user is not None
                and (row.received_at - last_user <= self.options.participation_seconds)
            ):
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

    def interrupted(self, *, session: Session, group_id: str, role_id: str, after: int) -> bool:
        """只由指向该角色的真实关系中断当前生成轮次。"""
        events = self._events(session = session, group_id = group_id, after = after, limit = None)
        return any(
            row.sender_id != role_id and role_id in events.targets[row.id]
            for row in events.eligible
        )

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
                usable = [
                    row
                    for row in batch
                    if row.seq > member.joined_after and row.sender_id != role.id
                ]
                explicit = [row for row in usable if role.id in events.targets[row.id]]
                ordinary = [row for row in usable if row.sender_kind == 'user']
                if explicit:
                    participants.append((role.id, ordinary, explicit, 1))
                elif ordinary and member.silent_until <= now:
                    if (
                        role.id in in_progress
                        or member.waiting
                        or now - member.last_spoke <= self.options.participation_seconds
                    ):
                        participants.append((role.id, ordinary, [], 1))
                    else:
                        peripherals.append((role.id, ordinary))
            if peripherals:
                chance = min(1, self.options.expected_extra / len(peripherals))
                participants.extend(
                    (role_id, ordinary, [], 2)
                    for role_id, ordinary in peripherals
                    if random.random() < chance
                )
            for role_id, ordinary, explicit, priority in participants:
                direct = {row.id for row in explicit}
                for row in {row.id: row for row in ordinary + explicit}.values():
                    session.add(
                        instance = GroupInput(
                            group_id = group_id,
                            role_id = role_id,
                            message_id = row.id,
                            priority = (
                                0 if row.id in direct and row.sender_kind == 'user' else priority
                            ),
                        )
                    )
                assigned.add(role_id)
            room.routed_seq = batch[-1].seq
            for role_id in sorted(assigned):
                ensure_group_task(session = session, group_id = group_id, role_id = role_id)

    def discard_expired(self, *, session: Session, task: ReplyTask) -> bool:
        """阶段 4 的纯 AI 衍生任务只在用户参与窗口启动。"""
        has_user = session.scalar(
            statement = inbox(
                group_id = task.conversation_id,
                role_id = task.role_id,
            )
            .where(Message.sender_kind == 'user')
            .limit(1)
        )
        if has_user is not None or user_recent(
            session = session,
            group_id = task.conversation_id,
            now = time.time(),
            window = self.options.participation_seconds,
        ):
            return False
        task.status = 'paused'
        session.execute(
            statement = update(GroupInput)
            .where(
                GroupInput.group_id == task.conversation_id,
                GroupInput.role_id == task.role_id,
                GroupInput.handled_by.is_(None),
            )
            .values(handled_by = 'expired')
        )
        return True
