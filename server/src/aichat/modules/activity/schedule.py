"""持久预约、默认活动和任务启动资格。"""

import hashlib
import math
import random
import time
from datetime import datetime, time as day_time, timedelta
from uuid import uuid4
from zoneinfo import ZoneInfo

from sqlalchemy import and_, func, or_, select, update
from sqlalchemy.orm import Session

from aichat.config import ActivityOptions
from aichat.modules.activity.billing import ActivityBilling
from aichat.modules.chat.messages import pending_messages
from aichat.modules.groups.inputs import DIRECT, inbox
from aichat.modules.moments.access import records
from aichat.storage.database import Database
from aichat.storage.groups import GroupInput, GroupMember, GroupRoom
from aichat.storage.moments import MomentEvent, MomentRecord
from aichat.storage.tables import (
    OPEN_REPLY_STATES, RUNNING_REPLY_STATES, Account, Appointment, Conversation, Message, ReplyRound, ReplyTask, Role,
)

ACTIVE_WAKES = ('scheduled', 'waiting')


def cancel_wakes(
    *,
    session: Session,
    conversation_id: str,
    role_id: str | None = None,
    group_default: bool = False,
    keep_wait: bool = False,
) -> None:
    """输入或关系变化可替代相关的预约。"""
    change = update(Appointment).where(
        Appointment.conversation_id == conversation_id,
        Appointment.status.in_(ACTIVE_WAKES),
    )
    if group_default:
        change = change.where(Appointment.role_id.is_(None))
    elif role_id is not None:
        change = change.where(Appointment.role_id == role_id)
    if keep_wait:
        change = change.where(Appointment.decision['kind'].as_string() != 'wait')
    session.execute(statement = change.values(status = 'cancelled'))


def _offset_transition(*, zone: ZoneInfo, before: int, after: int) -> int:
    """在同一墙上时间的两种映射之间定位实际拨钟秒。"""
    offset = datetime.fromtimestamp(before, tz = zone).utcoffset()
    while after - before > 1:
        middle = (before + after) // 2
        if datetime.fromtimestamp(middle, tz = zone).utcoffset() == offset:
            before = middle
        else:
            after = middle
    return after


def quiet_until(*, config: dict, timezone: str, now: float) -> float:
    """返回当前静默段在实际时间线上首次结束的时刻。"""
    hours = config.get('quiet_hours')
    if hours is None:
        return 0
    start, end = hours['start'], hours['end']
    zone = ZoneInfo(key = timezone)
    local = datetime.fromtimestamp(now, tz = zone)

    def is_quiet(value: datetime) -> bool:
        minute = value.hour * 60 + value.minute
        return start <= minute < end if start < end else minute >= start or minute < end

    if not is_quiet(local):
        return 0

    candidates = set()
    # 拨钟可能跨越日期，也可能跳过整个本地日期。
    for days in range(-1, 3):
        day = local.date() + timedelta(days = days)
        for minute in (start, end):
            boundary = datetime.combine(day, day_time(hour = minute // 60, minute = minute % 60), tzinfo = zone)
            first = int(boundary.replace(fold = 0).timestamp())
            second = int(boundary.replace(fold = 1).timestamp())
            for instant in {first, second}:
                if datetime.fromtimestamp(instant, tz = zone) == boundary:
                    candidates.add(instant)
            if first != second:
                candidates.add(_offset_transition(zone = zone, before = min(first, second), after = max(first, second)))

    return float(next(
        instant for instant in sorted(candidates)
        if instant > now and not is_quiet(datetime.fromtimestamp(instant, tz = zone))
    ))


def role_slot_available(*, session: Session, task: ReplyTask) -> bool:
    """聊天和朋友圈共用角色执行位置，在任务认领事务内检查。"""
    if task.status != 'queued':
        return False
    running = select(ReplyTask.id).where(
        ReplyTask.role_id == task.role_id,
        ReplyTask.status.in_(RUNNING_REPLY_STATES),
    )
    return session.scalar(statement = running.limit(1)) is None


class ActivitySchedule:
    """预约提供检查机会，统一由任务认领取得实际执行资格。"""

    def __init__(
        self, *, database: Database, options: ActivityOptions, billing: ActivityBilling,
        participation_seconds: float,
    ):
        self.database = database
        self.options = options
        self.billing = billing
        self.participation_seconds = participation_seconds
        self.next_scan = 0.0

    def interval(self, *, scene: str, unanswered: int = 0) -> float:
        base = {
            'group': self.options.group_seconds,
            'private': self.options.private_seconds,
            'browse': self.options.moment_browse_seconds,
            'publish': self.options.moment_publish_seconds,
        }[scene]
        factor = min(self.options.unanswered_max_factor, 1 + unanswered * self.options.unanswered_step)
        jitter = self.options.jitter_fraction
        return base * factor * random.uniform(1 - jitter, 1 + jitter)

    def spread(self, *, key: str) -> float:
        # 稳定抖动使重复检查共享同一个可执行时刻。
        seed = int.from_bytes(hashlib.blake2s(key.encode(), digest_size = 4).digest()) / 0xFFFFFFFF
        return self.options.resume_min_seconds + seed * (
            self.options.resume_max_seconds - self.options.resume_min_seconds
        )

    def group_autonomy_changed(
        self, *, session: Session, group_id: str, enabled: bool, role_id: str | None = None,
    ) -> None:
        """取消尚未启动的预约，待处理的新输入仍按当前规则认领。"""
        queued = select(ReplyTask).where(
            ReplyTask.conversation_id == group_id,
            ReplyTask.status == 'queued', ReplyTask.config_snapshot.is_(None),
        )
        if role_id is not None:
            queued = queued.where(ReplyTask.role_id == role_id)
        if not enabled:
            cancel_wakes(session = session, conversation_id = group_id, role_id = role_id, keep_wait = True)
            timeouts = update(Appointment).where(
                Appointment.conversation_id == group_id,
                Appointment.status == 'scheduled',
                Appointment.decision['kind'].as_string() == 'wait',
            )
            if role_id is not None:
                timeouts = timeouts.where(Appointment.role_id == role_id)
            session.execute(statement = timeouts.values(status = 'waiting', due_at = None, deferred_until = 0))
        now = time.time()
        for task in session.scalars(statement = queued):
            task.claim_after = now + self.spread(key = task.id) if enabled else 0

    def _last_user(self, *, session: Session, conversation_id: str) -> Message | None:
        return session.scalar(
            statement = select(Message)
            .where(Message.conversation_id == conversation_id, Message.sender_kind == 'user')
            .order_by(Message.seq.desc())
            .limit(1),
        )

    def _unanswered(self, *, session: Session, conversation_id: str) -> int:
        user = self._last_user(session = session, conversation_id = conversation_id)
        return session.scalar(
            statement = select(func.count(func.distinct(Message.task_id))).where(
                Message.conversation_id == conversation_id,
                Message.seq > (user.seq if user else 0),
                Message.sender_kind == 'role',
            ),
        )

    def _new_wake(
        self, *, session: Session, conversation_id: str, account_id: str, decision: dict,
        when: float | None, role_id: str | None = None, source_task: str | None = None,
        intent_revision: int | None = None,
    ) -> None:
        session.add(
            instance = Appointment(
                id = str(uuid4()),
                conversation_id = conversation_id,
                account_id = account_id,
                role_id = role_id,
                task_id = source_task,
                decision = decision,
                intent_revision = intent_revision,
                due_at = when,
                status = 'scheduled' if when is not None else 'waiting' if decision['kind'] == 'wait' else 'done',
            ),
        )

    def private_from_moment(self, *, session: Session, task: ReplyTask, role: Role, intent: str) -> None:
        """跨到私聊的意图交给私聊按自己的规则启动。"""
        if role.state != 'active' or not role.config.get('proactive_private'):
            return
        conversation_id = role.conversation_id
        conversation = session.get(entity = Conversation, ident = conversation_id)
        if (
            conversation.failed_task_id is not None
            or session.scalar(statement = pending_messages(conversation_id = conversation_id).limit(1)) is not None
        ):
            return
        existing = session.scalar(statement = select(Appointment).where(
            Appointment.conversation_id == conversation_id,
            Appointment.status == 'scheduled',
            Appointment.decision['kind'].as_string() != 'private_default',
        ).limit(1))
        if existing is None and session.scalar(statement = self._active(conversation_id = conversation_id).limit(1)) is None:
            self._new_wake(
                session = session, conversation_id = conversation_id, account_id = task.account_id,
                decision = {'kind': 'moment_chat', 'intent': intent},
                when = time.time(), role_id = role.id, source_task = task.id,
                intent_revision = role.memory_revision,
            )

    def recover(self, *, session: Session, now: float) -> None:
        """保留明确预约，错过的默认周期从恢复时刻重新计时。"""
        overdue = session.scalars(
            statement = select(Appointment).where(
                Appointment.status == 'scheduled',
                Appointment.due_at <= now,
            ),
        )
        for wake in overdue:
            kind = wake.decision['kind']
            spread = self.spread(key = wake.id)
            if kind in ('private_default', 'group_default'):
                scene = 'group' if kind == 'group_default' else 'private'
                running = session.scalar(
                    statement = self._active(conversation_id = wake.conversation_id).where(
                        ReplyTask.wake_id == wake.id, ReplyTask.config_snapshot.is_not(None),
                    ).limit(1),
                )
                if running is None:
                    self._restart_default(session = session, wake = wake, now = now + spread, scene = scene)
                else:
                    running.activity_after = now + spread
            else:
                wake.deferred_until = max(wake.deferred_until, now + spread)
        for task in session.scalars(
            statement = select(ReplyTask).where(
                ReplyTask.status == 'queued',
            ),
        ):
            if task.scene == 'moments':
                # 已冻结的直接用户评论任务保留原恢复或失败重试时刻，不叠加自主启动分散延迟。
                if task.config_snapshot is not None and task.activity_kind == 'event' and task.autonomous is False:
                    continue
                if task.config_snapshot is None and session.scalar(
                    statement = records(
                        session = session,
                        account_id = task.account_id,
                        viewer_id = task.role_id,
                        history = False,
                    ).join(MomentEvent, MomentEvent.comment_id == MomentRecord.id).where(
                        MomentEvent.role_id == task.role_id,
                        MomentEvent.handled.is_(False),
                        MomentEvent.user_input.is_(True),
                    ).limit(1),
                ) is not None:
                    continue
                task.activity_after = max(task.activity_after, now + self.spread(key = task.id))
                continue
            if task.autonomous:
                published_round = session.scalar(statement = select(ReplyRound)
                    .join(Message, and_(Message.task_id == ReplyRound.task_id, Message.generation == ReplyRound.generation))
                    .where(ReplyRound.task_id == task.id).order_by(Message.seq.desc()).limit(1))
                if published_round is not None and published_round.context['autonomous_scene'] is None:
                    task.activity_after = 0
                    task.claim_after = 0
                    continue
            if task.wake_id is None or task.config_snapshot is not None:
                task.activity_after = max(task.activity_after, now + self.spread(key = task.id))

    def _restart_default(self, *, session: Session, wake: Appointment, now: float, scene: str) -> None:
        """候选进度重置时一起解除旧任务关联，独立输入仍可领取。"""
        for task in session.scalars(statement = self._active(conversation_id = wake.conversation_id).where(
            ReplyTask.wake_id == wake.id,
        )):
            task.wake_id = None
            incoming = (
                inbox(group_id = task.conversation_id, role_id = task.role_id)
                if scene == 'group' else pending_messages(conversation_id = task.conversation_id)
            )
            if session.scalar(statement = incoming.limit(1)) is None:
                task.status = 'paused'
        if scene == 'group':
            self._reset_group(wake = wake, now = now)
        else:
            unanswered = self._unanswered(session = session, conversation_id = wake.conversation_id)
            wake.due_at = now + self.interval(scene = scene, unanswered = unanswered)
            wake.deferred_until = 0

    def _active(self, *, conversation_id: str, role_id: str | None = None):
        query = select(ReplyTask).where(
            ReplyTask.conversation_id == conversation_id, ReplyTask.status.in_(OPEN_REPLY_STATES),
        )
        return query.where(ReplyTask.role_id == role_id) if role_id is not None else query

    def _group_last(self, *, session: Session, group_id: str) -> tuple[int, float]:
        row = session.execute(
            statement = select(Message.seq, Message.received_at)
            .where(Message.conversation_id == group_id)
            .order_by(Message.seq.desc())
            .limit(1),
        ).first()
        return tuple(row) if row else (0, 0.0)

    @staticmethod
    def _blocks_group_default(*, now: float, unavailable: set[str]):
        """只有已运行或具备当前席位的到期任务会占用群的检查机会。"""
        running_roles = select(ReplyTask.role_id).where(ReplyTask.status.in_(RUNNING_REPLY_STATES)).correlate(None)
        return or_(
            ReplyTask.status.in_(RUNNING_REPLY_STATES),
            and_(
                ReplyTask.status == 'queued', ReplyTask.claim_after <= now,
                ReplyTask.activity_after <= now, ReplyTask.role_id.not_in(unavailable),
                ReplyTask.role_id.not_in(running_roles),
            ),
        )

    def _seed_defaults(self, *, session: Session, now: float, unavailable: set[str]) -> None:
        work = select(ReplyTask.id).where(
            ReplyTask.conversation_id == Conversation.id,
            ReplyTask.status.in_(OPEN_REPLY_STATES),
        )
        positions = select(Appointment.id).where(
            Appointment.conversation_id == Conversation.id,
            Appointment.status.in_(ACTIVE_WAKES),
        )
        pending_user = select(Message.id).where(
            Message.conversation_id == Conversation.id,
            Message.sender_kind == 'user',
            Message.handled_by.is_(None),
        ).correlate(Conversation)
        roles = session.scalars(
            statement = select(Role)
            .join(Conversation, Conversation.id == Role.conversation_id)
            .where(
                Role.state == 'active',
                Role.config['proactive_private'].as_boolean().is_(True),
                Conversation.failed_task_id.is_(None),
                ~positions.exists(),
                ~work.exists(),
                ~pending_user.exists(),
            ),
        )
        for role in roles:
            unanswered = self._unanswered(session = session, conversation_id = role.conversation_id)
            self._new_wake(
                session = session, conversation_id = role.conversation_id, account_id = role.account_id,
                role_id = role.id, decision = {'kind': 'private_default'},
                when = now + self.interval(scene = 'private', unanswered = unanswered) + self.spread(key = role.id),
            )
        rooms = session.execute(
            statement = select(GroupRoom, Conversation.account_id)
            .join(Conversation, Conversation.id == GroupRoom.id)
            .where(
                GroupRoom.state == 'active', GroupRoom.allow_autonomy.is_(True),
                ~positions.where(Appointment.role_id.is_(None)).exists(),
                ~work.where(self._blocks_group_default(now = now, unavailable = unavailable)).exists(),
                select(GroupMember.role_id).where(
                    GroupMember.group_id == GroupRoom.id,
                    GroupMember.active.is_(True),
                    GroupMember.allow_autonomy.is_(True),
                    GroupMember.failed_task_id.is_(None),
                ).exists(),
            ),
        )
        for room, account_id in rooms:
            self._new_wake(
                session = session, conversation_id = room.id, account_id = account_id,
                decision = {'kind': 'group_default'},
                when = now + self.interval(scene = 'group') + self.spread(key = room.id),
            )

    def pump(self, *, now: float, busy_roles: set[str] | None = None) -> None:
        """群检查一次只将一个候选交给执行器。"""
        if now < self.next_scan:
            return
        self.next_scan = now + self.options.scan_seconds
        unavailable = set(busy_roles or ())
        with self.database.session(write = True) as session:
            self._seed_defaults(session = session, now = now, unavailable = unavailable)
            due = list(session.scalars(
                statement = select(Appointment).where(
                    Appointment.status == 'scheduled', Appointment.due_at <= now,
                    Appointment.deferred_until <= now,
                ).order_by(Appointment.due_at),
            ))
            for wake in due:
                active = self._active(conversation_id = wake.conversation_id)
                pending = session.scalar(statement = select(ReplyTask).where(
                    ReplyTask.conversation_id == wake.conversation_id,
                    ReplyTask.wake_id == wake.id,
                    ReplyTask.status.in_(OPEN_REPLY_STATES),
                ).limit(1))
                if pending is not None:
                    if (
                        wake.role_id is not None or pending.status != 'queued'
                        or pending.config_snapshot is not None or pending.role_id not in unavailable
                    ):
                        continue
                    alternatives = set(wake.decision['candidates']) - unavailable - {pending.role_id}
                    if not alternatives:
                        continue
                    group_input = session.scalar(statement = select(GroupInput.message_id).where(
                        GroupInput.group_id == wake.conversation_id, GroupInput.role_id == pending.role_id,
                        GroupInput.handled_by.is_(None),
                    ).limit(1))
                    pending.wake_id = None
                    if group_input is None:
                        pending.status = 'paused'
                    session.flush()
                role_id = wake.role_id if wake.role_id else self._probe(
                    session = session, wake = wake, now = now, unavailable = unavailable,
                )
                if role_id is None or session.scalar(statement = active.where(ReplyTask.role_id == role_id).limit(1)):
                    continue
                session.add(
                    instance = ReplyTask(
                        id = str(uuid4()), account_id = session.get(entity = Role, ident = role_id).account_id,
                        role_id = role_id,
                        conversation_id = wake.conversation_id, wake_id = wake.id,
                        status = 'queued', created_at = now,
                    ),
                )
                session.flush()
                if wake.role_id is None:
                    unavailable.add(role_id)

    def _probe(self, *, session: Session, wake: Appointment, now: float, unavailable: set[str]) -> str | None:
        room = session.get(entity = GroupRoom, ident = wake.conversation_id)
        if room.state != 'active' or not room.allow_autonomy:
            wake.status = 'cancelled'
            return None
        seq, last_seen = self._group_last(session = session, group_id = room.id)
        if now - last_seen <= self.participation_seconds or wake.decision.get('after', seq) != seq:
            self._reset_group(wake = wake, now = max(now, last_seen + self.participation_seconds))
            return None
        active = self._active(conversation_id = room.id)
        if session.scalar(statement = active.where(
            self._blocks_group_default(now = now, unavailable = unavailable),
        ).limit(1)):
            return None
        candidates = wake.decision.get('candidates')
        if candidates is None:
            roles = [
                role_id for role_id, owner in session.execute(statement = select(Role.id, Role.account_id)
                .join(GroupMember, GroupMember.role_id == Role.id).where(
                    GroupMember.group_id == room.id,
                    GroupMember.active.is_(True),
                    GroupMember.allow_autonomy.is_(True),
                    GroupMember.failed_task_id.is_(None),
                ).order_by(Role.id))
                if self.billing.limits(session = session, account_id = owner).group
            ]
            random.shuffle(roles)
            candidates = roles
        busy = []
        while candidates:
            member = session.get(entity = GroupMember, ident = (room.id, candidates[0]))
            pending = session.scalar(statement = active.where(ReplyTask.role_id == member.role_id).limit(1))
            if member.active and member.allow_autonomy and member.failed_task_id is None and not pending:
                if member.role_id not in unavailable:
                    wake.decision = wake.decision | {'after': seq, 'candidates': candidates + busy}
                    return member.role_id
                busy.append(member.role_id)
            candidates = candidates[1:]
        if busy:
            wake.decision = wake.decision | {'after': seq, 'candidates': busy}
            return None
        self._finish_probe(wake = wake, now = now, spoke = False)
        return None

    def _reset_group(self, *, wake: Appointment, now: float) -> None:
        wake.decision = {'kind': 'group_default'}
        wake.due_at = now + self.interval(scene = 'group')
        wake.deferred_until = 0

    def eligibility_at(
        self, *, session: Session, task: ReplyTask, role_config: dict, preferred_at: float,
        continuing: bool, now: float,
    ) -> float:
        """跨场景共用的静默与额度入口，保留角色的预期时刻。"""
        zone = session.get(entity = Account, ident = task.account_id).timezone
        key = [zone, role_config.get('quiet_hours')]
        gate = task.quiet_gate
        if gate and gate['setting'] != key:
            task.quiet_gate = gate = None
        until = quiet_until(config = role_config, timezone = zone, now = now)
        if until and (not gate or gate['until'] < until):
            task.quiet_gate = gate = {'setting': key, 'until': until + self.spread(key = task.id)}
        limit = self.billing.earliest(
            session = session, account_id = task.account_id, scene = task.scene,
            continuing = continuing, now = now,
        )
        return max(preferred_at, gate['until'] if gate else 0, limit)

    def claim(
        self, *, session: Session, task: ReplyTask, room: GroupRoom | None, role: Role, now: float,
    ) -> bool:
        """每次启动重读参与、静默和费用，用户输入优先取得执行机会。"""
        scene = 'group' if room else 'private'
        user = self._last_user(session = session, conversation_id = task.conversation_id)
        wake = session.get(entity = Appointment, ident = task.wake_id) if task.wake_id else None
        inputs = []
        member = None
        if room:
            member = session.get(entity = GroupMember, ident = (room.id, role.id))
            inputs = list(session.execute(
                statement = select(Message.sender_kind, GroupInput.priority)
                .join(GroupInput, GroupInput.message_id == Message.id)
                .where(
                    GroupInput.group_id == room.id, GroupInput.role_id == role.id,
                    GroupInput.handled_by.is_(None),
                ),
            ))
            direct = any(sender == 'user' for sender, _ in inputs)
        else:
            direct = session.scalar(statement = pending_messages(conversation_id = task.conversation_id).limit(1)) is not None
        if task.manual_retry or direct or (inputs and user is not None and now - user.received_at <= self.participation_seconds):
            task.claim_after = 0
            if direct or inputs:
                self._claim_input_wait(session = session, task = task)
            if wake and wake.status == 'scheduled':
                wake.status = 'cancelled'
            task.wake_id = None
            task.autonomous = False if task.autonomous is None else task.autonomous
            task.scene = scene
            return True
        if task.config_snapshot is not None:
            task.claim_after = task.activity_after if task.autonomous else 0
            return task.claim_after <= now
        if wake and wake.status != 'scheduled':
            task.wake_id = None
            wake = None
        if not (wake or inputs):
            task.status = 'paused'
            return False
        if room:
            if not (room.allow_autonomy and member.allow_autonomy):
                if wake and wake.role_id is None:
                    self._advance_probe(wake = wake, now = now, spoke = False, asked = False)
                    task.wake_id = None
                if inputs:
                    task.claim_after = None
                else:
                    task.status = 'paused'
                return False
        kind = wake.decision['kind'] if wake else ''
        if wake and room and kind == 'group_default':
            seq, _ = self._group_last(session = session, group_id = room.id)
            after = wake.decision.get('after')
            if seq != after:
                if after is not None:
                    self._reset_group(wake = wake, now = now)
                task.wake_id = None
                if not inputs:
                    task.status = 'paused'
                    return False
                wake = None
                kind = ''
        if not room:
            unanswered = self._unanswered(session = session, conversation_id = task.conversation_id)
            setting = 'unanswered_followup' if unanswered and kind in ('continue', 'wait') else 'proactive_private'
            if not role.config.get(setting):
                if wake is not None:
                    wake.status = 'cancelled'
                task.status = 'paused'
                return False
        due = (
            task.activity_after
            if inputs and kind == 'group_default'
            else max(task.activity_after, (wake.due_at or 0) if wake else 0, wake.deferred_until if wake else 0)
        )
        if due > now:
            if kind == 'group_default':
                self._advance_probe(wake = wake, now = now, spoke = False, asked = False, deferred = due)
                task.wake_id = None
                if inputs:
                    task.claim_after = due
                else:
                    task.status = 'paused'
            else:
                task.claim_after = due
            return False
        continued = (
            kind in ('continue', 'wait')
            or any(sender == 'role' and priority >= DIRECT for sender, priority in inputs)
        )
        task.scene = scene
        eligible_at = self.eligibility_at(
            session = session, task = task, role_config = role.config,
            preferred_at = due, continuing = continued, now = now,
        )
        if eligible_at > now:
            if kind == 'group_default':
                self._advance_probe(wake = wake, now = now, spoke = False, asked = False, deferred = eligible_at)
                task.wake_id = None
                if inputs:
                    task.claim_after = eligible_at if math.isfinite(eligible_at) else None
                else:
                    task.status = 'paused'
            else:
                task.claim_after = eligible_at if math.isfinite(eligible_at) else None
            return False
        if inputs and wake and kind == 'group_default':
            wake.status = 'cancelled'
            task.wake_id = None
        task.autonomous = True if task.autonomous is None else task.autonomous
        task.claim_after = 0
        if inputs and self._claim_input_wait(session = session, task = task):
            if wake and wake.status == 'scheduled':
                wake.status = 'cancelled'
            return True
        if task.wake_id is not None:
            if kind == 'wait':
                self._use_wait(task = task, wake = wake, by_input = False)
            else:
                task.trigger = self._trigger(wake = wake)
        return True

    def _claim_input_wait(self, *, session: Session, task: ReplyTask) -> bool:
        """真实输入和超时通过同一个预约交接意图。"""
        if task.config_snapshot is not None or task.manual_retry:
            return False
        wake = session.scalar(statement = select(Appointment).where(
            Appointment.conversation_id == task.conversation_id,
            Appointment.role_id == task.role_id,
            Appointment.status.in_(ACTIVE_WAKES),
            Appointment.decision['kind'].as_string() == 'wait',
        ))
        if wake is None:
            return False
        self._use_wait(task = task, wake = wake, by_input = True)
        return True

    def _use_wait(self, *, task: ReplyTask, wake: Appointment, by_input: bool) -> None:
        """执行资格取得后，将一次性等待交给已领取的任务。"""
        task.trigger = self._trigger(wake = wake) | {'by_input': by_input}
        task.wake_id = None
        wake.status = 'used'

    @staticmethod
    def _trigger(*, wake: Appointment) -> dict:
        return {
            'kind': wake.decision['kind'],
            'intent': wake.decision.get('intent', ''),
            'intent_revision': wake.intent_revision,
        }

    def input_context(self, *, session: Session, task: ReplyTask, memory_revision: int) -> dict | None:
        """预约的自由文本和产生它的记忆授权一同失效。"""
        trigger = task.trigger
        if task.wake_id is not None:
            wake = session.get(entity = Appointment, ident = task.wake_id)
            if wake.role_id is None:
                seq, _ = self._group_last(session = session, group_id = task.conversation_id)
                if wake.decision.get('opened_by') or seq != wake.decision['after']:
                    return None
            elif wake.status != 'scheduled':
                return None
            trigger = self._trigger(wake = wake)
        if trigger is None:
            return None
        return {
            'kind': trigger['kind'],
            'intent': trigger['intent'] if trigger['intent_revision'] == memory_revision else '',
            'intent_revision': trigger['intent_revision'],
            'by_input': trigger.get('by_input', False),
            'followup': task.config_snapshot['role'].get('unanswered_followup', False),
        }

    def searching(self, *, session: Session, task: ReplyTask) -> bool:
        """群默认任务发出第一句以后转入常规交流。"""
        if task.wake_id is not None:
            wake = session.get(entity = Appointment, ident = task.wake_id)
            return wake.role_id is None and not wake.decision.get('opened_by')
        if not task.trigger or task.trigger['kind'] != 'group_default':
            return False
        return session.scalar(statement = select(Message.id).where(Message.task_id == task.id).limit(1)) is None

    def published(self, *, session: Session, task: ReplyTask) -> None:
        if task.wake_id is not None and self.searching(session = session, task = task):
            wake = session.get(entity = Appointment, ident = task.wake_id)
            wake.decision = wake.decision | {'opened_by': task.id}

    def _advance_probe(
        self, *, wake: Appointment, now: float, spoke: bool, asked: bool = True, deferred: float | None = None,
    ) -> None:
        remaining = wake.decision['candidates'][1:]
        attempts_left = wake.decision.get('attempts_left', self.options.group_candidates) - int(asked)
        deferred_times = wake.decision.get('candidate_ready_at', {})
        if deferred is not None and math.isfinite(deferred):
            deferred_times = deferred_times | {wake.decision['candidates'][0]: deferred}
        if spoke or not remaining or not attempts_left:
            self._finish_probe(wake = wake, now = now, spoke = spoke, deferred_times = deferred_times)
        else:
            wake.decision = wake.decision | {
                'candidates': remaining,
                'attempts_left': attempts_left,
                'candidate_ready_at': deferred_times,
            }

    def _finish_probe(
        self, *, wake: Appointment, now: float, spoke: bool, deferred_times: dict[str, float] | None = None,
    ) -> None:
        """候选用尽时按下一次默认计时和仍在等待的候选恢复时间安排检查。"""
        if deferred_times is None:
            deferred_times = wake.decision.get('candidate_ready_at', {})
        self._reset_group(wake = wake, now = now)
        if not spoke:
            wake.due_at = min([wake.due_at, *(value for value in deferred_times.values() if value > now)])

    def finish(
        self, *, session: Session, task: ReplyTask, decision: dict | None, spoke: bool, pending: bool,
        memory_revision: int | None = None,
    ) -> None:
        """批次提交后推进群候选，或保存当前角色的新预约。"""
        now = time.time()
        if task.wake_id:
            wake = session.get(entity = Appointment, ident = task.wake_id)
            if wake.status == 'scheduled':
                if wake.role_id is None:
                    self._advance_probe(wake = wake, now = now, spoke = spoke)
                else:
                    wake.status = 'used'
        if decision is None or pending:
            return
        scene = task.scene
        kind = decision['kind']
        delay = decision.get('delay_seconds')
        cancel_wakes(session = session, conversation_id = task.conversation_id, role_id = task.role_id)
        if scene == 'group':
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            member = session.get(entity = GroupMember, ident = (room.id, task.role_id))
            if not (room.allow_autonomy and member.allow_autonomy):
                if kind != 'wait':
                    return
                delay = None
        if scene == 'private' and not (kind == 'wait' and delay is None):
            role = session.get(entity = Role, ident = task.role_id)
            unanswered = self._unanswered(session = session, conversation_id = task.conversation_id)
            setting = 'unanswered_followup' if unanswered and kind in ('continue', 'wait') else 'proactive_private'
            if not role.config.get(setting):
                return
        when = now + delay if kind != 'end' and delay is not None else None
        if scene == 'private' and kind == 'end':
            when = now + self.interval(scene = scene, unanswered = unanswered)
            decision = {'kind': 'private_default'}
        if scene == 'private' or when is not None or kind == 'wait':
            self._new_wake(
                session = session, conversation_id = task.conversation_id, account_id = task.account_id,
                role_id = task.role_id, source_task = task.id, decision = decision, when = when,
                intent_revision = memory_revision,
            )
