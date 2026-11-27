"""朋友圈的浏览、发布和直接响应共用角色执行队列。"""

import asyncio
import json
import logging
import time
from dataclasses import dataclass
from datetime import datetime
from math import isfinite
from typing import Literal
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo

from pydantic import BaseModel, Field, ValidationError, model_validator
from sqlalchemy import select, update
from sqlalchemy.orm import Session

from aichat.adapters.chat_completions import CompletionGateway, ModelFailure
from aichat.adapters.credentials import CredentialFailure
from aichat.adapters.request_scope import ReplyScopeChanged, guard_requests
from aichat.config import ModelService, Settings
from aichat.modules.accounts import AccountError
from aichat.modules.activity.schedule import ActivitySchedule, role_slot_available
from aichat.modules.chat.recall import Recall
from aichat.modules.media.processing import MediaProcessor, frames, text_block
from aichat.modules.memory.search import Memory, MemoryScope, SearchRequest
from aichat.modules.model_selection import RoleModelMissing, select_role_model
from aichat.modules.moments.access import records
from aichat.modules.moments.memory import SOURCE, body
from aichat.modules.moments.store import Moments, record_payload
from aichat.modules.schemas import NextAction
from aichat.storage.moments import MomentClock, MomentEvent, MomentRecord, MomentSeen
from aichat.storage.tables import OPEN_REPLY_STATES, Account, ReplyTask, Role

logger = logging.getLogger(__name__)
CLOCK_SETTINGS = {'browse': 'browse_moments', 'publish': 'publish_moments'}
MAX_EVENT_RETRIES = 1


class MomentAction(BaseModel):
    """互动指向当轮可访问的动态或具体评论。"""

    kind: Literal['publish', 'like', 'comment', 'private']
    post_id: UUID | None = None
    reply_to_comment_id: UUID | None = None
    text: str = Field(default = '', max_length = 4000)

    @model_validator(mode = 'after')
    def content(self):
        self.text = self.text.strip()
        if self.kind != 'publish' and self.post_id is None:
            raise ValueError('互动需指定动态')
        if self.kind != 'like' and not self.text:
            raise ValueError('需要正文或私聊意图')
        return self


class MomentDecision(BaseModel):
    """一次活动可以沉默，并决定该活动何时再次检查。"""

    actions: list[MomentAction] = Field(max_length = 4)
    next_action: NextAction


@dataclass
class MomentInput:
    """本轮关注与实际领取的评论分别记录，发布时按当前访问资格复核。"""

    focus: list[dict]
    event_ids: list[str]
    threads: dict[str, list[dict]]
    intent: str
    pictures: list[tuple[str, str]]
    memory_revision: int

    @property
    def records(self) -> set[str]:
        return {row['id'] for row in self.focus} | {
            row['id'] for thread in self.threads.values() for row in thread
        }


class MomentActivity:
    """持久化机会先入队，实际开始时才检查角色状态和场景额度。"""

    def __init__(
        self,
        *,
        moments: Moments,
        schedule: ActivitySchedule,
        settings: Settings,
        gateway: CompletionGateway,
        memory: Memory,
        media: MediaProcessor,
    ):
        self.moments = moments
        self.database = moments.database
        self.schedule = schedule
        self.settings = settings
        self.gateway = gateway
        self.memory = memory
        self.media = media
        self.options = settings.activity
        self.next_scan = 0.0

    def recover(self, *, now: float) -> None:
        """错过的默认检查重新计时，角色预约保留意图并分散执行。"""
        with self.database.session(write = True) as session:
            for clock in session.scalars(statement = select(MomentClock).where(MomentClock.due_at <= now)):
                delay = 0 if clock.explicit else self.schedule.interval(scene = clock.kind)
                clock.due_at = now + delay + self.schedule.spread(key = f'{clock.role_id}:{clock.kind}')

    def _pending(self, *, session: Session, role: Role):
        query = records(session = session, account_id = role.account_id, viewer_id = role.id, history = False)
        return query.join(MomentEvent, MomentEvent.comment_id == MomentRecord.id).where(
            MomentEvent.role_id == role.id, MomentEvent.handled.is_(False),
        )

    def _clock(self, *, session: Session, role: Role, kind: str, now: float) -> MomentClock | None:
        clock = session.get(entity = MomentClock, ident = (role.id, kind))
        if not role.config.get(CLOCK_SETTINGS[kind]):
            if clock is not None:
                session.delete(instance = clock)
            return None
        if clock is None:
            clock = MomentClock(
                role_id = role.id, kind = kind,
                due_at = now + self.schedule.interval(scene = kind)
                + self.schedule.spread(key = f'{role.id}:{kind}'),
            )
            session.add(instance = clock)
        return clock

    @staticmethod
    def _waiting_for_event(clock: MomentClock | None) -> bool:
        return clock is not None and clock.explicit and clock.due_at is None

    def pump(self, *, now: float) -> None:
        """合并待响应评论，明确触发可以抢在尚未开始的例行活动前面。"""
        if now < self.next_scan:
            return
        self.next_scan = now + self.options.scan_seconds
        with self.database.session(write = True) as session:
            roles = list(session.scalars(statement = select(Role).where(Role.state != 'revoked')))
            open_tasks = {task.role_id: task for task in session.scalars(statement = select(ReplyTask).where(
                ReplyTask.scene == SOURCE, ReplyTask.status.in_(OPEN_REPLY_STATES),
            ))}
            pending_roles = set(session.scalars(statement = select(MomentEvent.role_id).where(
                MomentEvent.handled.is_(False),
            ).distinct()))
            for role in roles:
                clocks = [
                    clock
                    for kind in CLOCK_SETTINGS
                    if (clock := self._clock(session = session, role = role, kind = kind, now = now))
                ]
                opened = open_tasks.get(role.id)
                if opened and (opened.status != 'queued' or opened.config_snapshot is not None):
                    continue
                due = [clock for clock in clocks if clock.due_at is not None and clock.due_at <= now]
                has_event = False
                if role.id in pending_roles:
                    eligible = self._pending(session = session, role = role)
                    eligible_ids = eligible.with_only_columns(MomentRecord.id)
                    session.execute(statement = update(MomentEvent).where(
                        MomentEvent.role_id == role.id, MomentEvent.handled.is_(False),
                        MomentEvent.comment_id.not_in(eligible_ids),
                    ).values(handled = True))
                    has_event = session.scalar(statement = eligible.limit(1)) is not None
                kind = min(due, key = lambda clock: clock.due_at).kind if due else None
                if has_event:
                    kind = 'event'
                if opened:
                    if kind is None:
                        opened.status = 'paused'
                    elif opened.activity_kind != kind:
                        opened.activity_kind = kind
                        opened.quiet_gate = None
                        opened.claim_after = 0
                elif kind is not None:
                    session.add(instance = ReplyTask(
                        id = str(uuid4()),
                        account_id = role.account_id,
                        role_id = role.id,
                        scene = SOURCE,
                        activity_kind = kind,
                        status = 'queued',
                        created_at = now,
                    ))

    def claim(self, *, task_id: str, models: dict, now: float) -> bool:
        """用户触发正常执行，已经开始的活动保留配置与自主归属。"""
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            role = session.get(entity = Role, ident = task.role_id)
            if role.state == 'revoked' or not role_slot_available(
                session = session, task = task,
            ):
                return False
            if task.config_snapshot is not None:
                if task.activity_after > now:
                    return False
                task.status = 'preparing'
                task.claim_after = 0
                return True
            kind = task.activity_kind
            pending = self._pending(session = session, role = role)
            # 同一认领事务内清理已不可见的未处理评论，避免旧不可见事件绕过分散延迟。
            eligible_ids = pending.with_only_columns(MomentRecord.id)
            session.execute(statement = update(MomentEvent).where(
                MomentEvent.role_id == role.id,
                MomentEvent.handled.is_(False),
                MomentEvent.comment_id.not_in(eligible_ids),
            ).values(handled = True))
            has_event = session.scalar(statement = pending.limit(1)) is not None
            if has_event:
                task.activity_kind = kind = 'event'
            if kind == 'event':
                if not has_event:
                    task.status = 'paused'
                    return False
                direct = session.scalar(statement = pending.where(MomentEvent.user_input.is_(True)).limit(1)) is not None
                clock = session.get(entity = MomentClock, ident = (role.id, 'browse'))
                if not (role.config.get(CLOCK_SETTINGS['browse']) and self._waiting_for_event(clock)):
                    clock = None
            else:
                clock = session.get(entity = MomentClock, ident = (role.id, kind))
                if (
                    not role.config.get(CLOCK_SETTINGS[kind]) or clock is None
                    or clock.due_at is None or clock.due_at > now
                ):
                    task.status = 'paused'
                    return False
                direct = False
            if direct:
                task.activity_after = 0
            else:
                if task.activity_after > now:
                    return False
                eligible_at = self.schedule.eligibility_at(
                    session = session, task = task, role_config = role.config,
                    preferred_at = now, continuing = kind == 'event' or bool(clock and clock.explicit), now = now,
                )
                if eligible_at > now:
                    task.claim_after = eligible_at if isfinite(eligible_at) else None
                    return False
            user = session.get(entity = Account, ident = task.account_id)
            task.autonomous = not direct
            task.config_snapshot = {
                'role': role.config, 'models': models,
                'user': {'id': user.id, 'nickname': user.nickname, 'timezone': user.timezone},
                'intent': clock.intent if clock is not None else '',
                'intent_revision': clock.intent_revision if clock is not None else None,
                'focus_ids': clock.focus_ids if clock is not None else [],
            }
            task.status = 'preparing'
            task.claim_after = 0
            return True

    def _context(self, *, task: ReplyTask) -> MomentInput:
        with self.database.session() as session:
            role = session.get(entity = Role, ident = task.role_id)
            current = records(session = session, account_id = task.account_id, viewer_id = task.role_id, history = False)
            kind = task.activity_kind
            snapshot = task.config_snapshot
            anchors = snapshot['focus_ids']
            intent = snapshot['intent'] if snapshot['intent_revision'] == role.memory_revision else ''
            threads = {}
            focus = []
            pictures = []
            if kind == 'event':
                query = self._pending(session = session, role = role)
                query = query.where(MomentEvent.user_input.is_(not task.autonomous))
                order = (MomentRecord.seq,)
            elif kind == 'publish':
                query = current.where(MomentRecord.author_id == role.id, MomentRecord.post_id.is_(None))
                order = (MomentRecord.seq.desc(),)
            else:
                order = (MomentRecord.seq,)
                if anchors:
                    query = current.where(MomentRecord.id.in_(anchors))
                else:
                    seen = select(MomentSeen.record_id).where(
                        MomentSeen.record_id == MomentRecord.id, MomentSeen.role_id == role.id,
                    ).correlate(MomentRecord).exists()
                    pending_events = select(MomentEvent.comment_id).where(
                        MomentEvent.role_id == role.id,
                        MomentEvent.handled.is_(False),
                    )
                    query = current.where(
                        ~seen,
                        MomentRecord.author_id != role.id,
                        MomentRecord.id.not_in(pending_events),
                    )
            selected = list(session.scalars(statement = query.order_by(*order).limit(self.options.moment_batch)))
            event_ids = [row.id for row in selected] if kind == 'event' else []
            if event_ids and anchors:
                previous_focus = list(session.scalars(
                    statement = current.where(MomentRecord.id.in_(anchors))
                    .order_by(MomentRecord.seq)
                    .limit(self.options.moment_batch),
                ))
                if previous_focus:
                    triggering = set(event_ids)
                    selected.extend(row for row in previous_focus if row.id not in triggering)
                else:
                    intent = ''
            for row in selected:
                post_id = row.post_id or row.id
                focus.append(record_payload(row = row) | {'text': body(row)})
                if post_id not in threads:
                    post = session.scalar(statement = current.where(MomentRecord.id == post_id))
                    pictures.extend((post_id, ident) for ident in post.images)
                    comments = list(session.scalars(statement = current.where(MomentRecord.post_id == post_id)
                        .order_by(MomentRecord.seq.desc()).limit(self.options.moment_batch)))
                    threads[post_id] = [
                        record_payload(row = item) | {'text': body(item)}
                        for item in (post, *reversed(comments))
                    ]
            return MomentInput(
                focus = focus,
                event_ids = event_ids,
                threads = threads,
                intent = intent,
                pictures = pictures,
                memory_revision = role.memory_revision,
            )

    async def _model_input(self, *, data: str, context: MomentInput, model: ModelService) -> str | list[dict]:
        if not context.pictures or 'vision' not in model.capabilities:
            return data
        blocks = [text_block(data)]
        for post_id, ident in context.pictures[:self.settings.media.images_per_round]:
            try:
                images = await asyncio.to_thread(frames, path = self.media.assets.path(asset_id = ident), maximum = 1)
            except (OSError, ValueError):
                blocks.append(text_block(f'动态 {post_id} 的一张图片读取失败。'))
            else:
                blocks.extend([text_block(f'动态 {post_id} 的图片：'), *images])
        return blocks

    def _running(self, *, task_id: str) -> bool:
        with self.database.session() as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            return task.status == 'preparing' and session.get(entity = Role, ident = task.role_id).state != 'revoked'

    def _check_context(self, *, session: Session, task: ReplyTask, context: MomentInput) -> None:
        """进行中的材料必须同时满足当前互动资格与记忆范围。"""
        role = session.get(entity = Role, ident = task.role_id)
        if task.status != 'preparing' or role.state == 'revoked' or role.memory_revision != context.memory_revision:
            raise ReplyScopeChanged()
        selected = context.records
        if not selected:
            return
        allowed = records(session = session, account_id = task.account_id, viewer_id = role.id, history = False)
        visible = set(session.scalars(statement = allowed.with_only_columns(MomentRecord.id).where(
            MomentRecord.id.in_(selected),
        )))
        if visible != selected:
            raise ReplyScopeChanged()

    def _check_request(self, *, session: Session, task_id: str, context: MomentInput) -> None:
        task = session.get(entity = ReplyTask, ident = task_id)
        self._check_context(session = session, task = task, context = context)

    def _requeue_event(
        self,
        *,
        task: ReplyTask,
        error: str,
        now: float,
        direct_only: bool,
    ) -> bool:
        """事件任务在重试上限内延迟重领，保留未处理的评论事件。"""
        if (
            task.status != 'preparing'
            or task.activity_kind != 'event'
            or task.generation >= MAX_EVENT_RETRIES
            or (direct_only and task.autonomous)
        ):
            return False
        task.generation += 1
        task.activity_after = max(
            task.activity_after,
            now + self.options.moment_event_retry_seconds,
        )
        task.status = 'queued'
        task.error = error
        return True

    def _retry_direct_event(self, *, task_id: str, error: str) -> bool:
        """用户评论遇到供应商失败时保留待处理记录，稍后再领一次。"""
        now = time.time()
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            return self._requeue_event(
                task = task,
                error = error,
                now = now,
                direct_only = True,
            )

    @staticmethod
    def _settle_events(*, session: Session, task: ReplyTask, comment_ids: list[str]) -> None:
        """完成与重试耗尽时，结算本轮选中的同类评论触发。"""
        session.execute(
            statement = update(MomentEvent)
            .where(
                MomentEvent.role_id == task.role_id,
                MomentEvent.comment_id.in_(comment_ids),
                MomentEvent.user_input.is_(not task.autonomous),
                MomentEvent.handled.is_(False),
            )
            .values(handled = True)
        )

    def _finish(
        self,
        *,
        task_id: str,
        context: MomentInput,
        decision: MomentDecision | None,
        error: str | None = None,
    ) -> None:
        """完成、写入互动与记录已处理位置共用一次事务。"""
        now = time.time()
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status != 'preparing':
                return
            self._check_context(session = session, task = task, context = context)
            role = session.get(entity = Role, ident = task.role_id)
            kind = task.activity_kind
            published = False
            actions = decision.actions if decision else ()
            for action in actions:
                if action.kind == 'publish':
                    if kind == 'publish' and not published:
                        self.moments.publish(
                            session = session,
                            account_id = task.account_id,
                            actor_id = role.id,
                            post_id = str(uuid4()),
                            text = action.text,
                            images = [],
                            audience = None,
                            task_id = task.id,
                        )
                        published = True
                    continue
                if kind == 'publish':
                    continue
                post_id = str(action.post_id)
                focused = [item for item in context.focus if (item['post_id'] or item['id']) == post_id]
                if not focused:
                    continue
                try:
                    post = self.moments.visible_post(
                        session = session, account_id = task.account_id, actor_id = role.id, post_id = post_id,
                    )
                    if action.kind == 'like':
                        self.moments.like(session = session, post = post, actor_id = role.id, liked = True)
                    elif action.kind == 'comment':
                        reply_to = str(action.reply_to_comment_id) if action.reply_to_comment_id else None
                        known = {item['id'] for item in [*focused, *context.threads[post_id]] if item['post_id']}
                        if reply_to is None or reply_to in known:
                            self.moments.comment(
                                session = session,
                                post = post,
                                actor_id = role.id,
                                text = action.text,
                                comment_id = str(uuid4()),
                                reply_to = reply_to,
                                mentions = [],
                                task_id = task.id,
                            )
                    else:
                        self.schedule.private_from_moment(session = session, task = task, role = role, intent = action.text)
                except AccountError:
                    continue
            if context.event_ids:
                self._settle_events(
                    session = session,
                    task = task,
                    comment_ids = context.event_ids,
                )
            if kind != 'publish' and error is None:
                for ident in context.records:
                    session.merge(instance = MomentSeen(role_id = role.id, record_id = ident))
            clock_kind = 'browse' if kind == 'event' else kind
            clock = self._clock(session = session, role = role, kind = clock_kind, now = now)
            self._plan_next(
                clock = clock,
                kind = kind,
                decision = decision,
                focus_ids = [item['id'] for item in context.focus],
                memory_revision = context.memory_revision,
                now = now,
            )
            if context.event_ids and error is None:
                publish_clock = self._clock(session = session, role = role, kind = 'publish', now = now)
                if self._waiting_for_event(publish_clock):
                    publish_clock.due_at = now
            task.status = 'failed' if error else 'done'
            task.error = error

    def _plan_next(
        self,
        *,
        clock: MomentClock | None,
        kind: str,
        decision: MomentDecision | None,
        focus_ids: list[str],
        memory_revision: int,
        now: float,
    ) -> None:
        """续约保留原关注记录，默认浏览继续发现新内容。"""
        if clock is None:
            return
        action = decision.next_action if decision else None
        explicit = action is not None and action.kind != 'end'
        if kind == 'event' and not explicit and (clock.due_at is not None or decision is None):
            return
        clock.explicit = explicit
        clock.intent = action.intent if explicit else ''
        clock.intent_revision = memory_revision if explicit else None
        clock.focus_ids = focus_ids[:self.options.moment_batch] if explicit and clock.kind == 'browse' else []
        if explicit:
            clock.due_at = now + action.delay_seconds if action.delay_seconds is not None else None
        else:
            clock.due_at = now + self.schedule.interval(scene = clock.kind)

    def _fail_unprepared(
        self,
        *,
        task_id: str,
        expected_generation: int | None = None,
        event_ids: list[str] | None = None,
    ) -> None:
        """前置读取或异常清理遇范围变化时，事件任务按统一上限重试并在耗尽后结算本批事件。"""
        now = time.time()
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if (
                task is None
                or task.status != 'preparing'
                or task.scene != SOURCE
                or (expected_generation is not None and task.generation != expected_generation)
            ):
                return
            kind = task.activity_kind
            role = session.get(entity = Role, ident = task.role_id)
            if kind == 'event':
                if self._requeue_event(
                    task = task,
                    error = '内部执行失败',
                    now = now,
                    direct_only = False,
                ):
                    return
                if role is not None:
                    if event_ids is not None:
                        settled_ids = event_ids
                    else:
                        pending = self._pending(session = session, role = role)
                        eligible_ids = pending.with_only_columns(MomentRecord.id)
                        session.execute(
                            statement = update(MomentEvent)
                            .where(
                                MomentEvent.role_id == role.id,
                                MomentEvent.handled.is_(False),
                                MomentEvent.comment_id.not_in(eligible_ids),
                            )
                            .values(handled = True)
                        )
                        settled_ids = list(
                            session.scalars(
                                statement = pending
                                .where(MomentEvent.user_input.is_(not task.autonomous))
                                .with_only_columns(MomentRecord.id)
                                .order_by(MomentRecord.seq)
                                .limit(self.options.moment_batch)
                            )
                        )
                    if settled_ids:
                        self._settle_events(
                            session = session,
                            task = task,
                            comment_ids = settled_ids,
                        )
                task.status = 'failed'
                task.error = '内部执行失败'
                return
            if role is not None and kind in CLOCK_SETTINGS:
                clock = self._clock(session = session, role = role, kind = kind, now = now)
                self._plan_next(
                    clock = clock,
                    kind = kind,
                    decision = None,
                    focus_ids = [],
                    memory_revision = role.memory_revision,
                    now = now,
                )
            task.status = 'failed'
            task.error = '内部执行失败'

    async def execute(self, *, task_id: str) -> None:
        """准备阶段整理资料，回复阶段只决定角色实际采取的行动。"""
        while True:
            task = None
            try:
                if not self._running(task_id = task_id):
                    return
                with self.database.session() as session:
                    task = session.get(entity = ReplyTask, ident = task_id)
                if task is None or task.status != 'preparing':
                    return
                context = self._context(task = task)
            except asyncio.CancelledError:
                raise
            except ReplyScopeChanged:
                continue
            except Exception:
                try:
                    self._fail_unprepared(
                        task_id = task_id,
                        expected_generation = task.generation if task is not None else None,
                    )
                except Exception:
                    logger.exception('朋友圈任务前置读取失败后未能释放占位 %s', task_id)
                raise
            with guard_requests(
                task_id = task_id,
                check = lambda session: self._check_request(session = session, task_id = task_id, context = context),
                autonomous_scene = lambda: task.scene if task.autonomous else None,
            ):
                try:
                    await self._execute(task = task, context = context)
                    return
                except ReplyScopeChanged:
                    continue

    async def _execute(self, *, task: ReplyTask, context: MomentInput) -> None:
        task_id = task.id
        try:
            if not context.focus and task.activity_kind != 'publish':
                self._finish(task_id = task_id, context = context, decision = None)
                return
            snapshot = task.config_snapshot
            profile = snapshot['role']
            prepare_model = select_role_model(snapshot = snapshot, stage = 'prepare')
            reply_model = select_role_model(snapshot = snapshot, stage = 'reply')
            scope = MemoryScope(
                account_id = task.account_id,
                role_id = task.role_id,
                conversation_id = SOURCE,
                model_conversation_id = SOURCE,
            )
            budget = profile.get('memory_budget')
            recall = Recall(
                memory = self.memory,
                scope = scope,
                task_id = task.id,
                budget = self.settings.memory.context_budget if budget is None else budget,
            )
            recent = {row['id']: row for thread in context.threads.values() for row in thread}
            recent.update({row['id']: row for row in context.focus})
            await recall.automatic(context = {
                'messages': list(recent.values()),
                'input_ids': [row['id'] for row in context.focus],
            })
            if task.activity_kind == 'publish' and recall.budget:
                await recall.call(name = 'search_memory', arguments = SearchRequest(query = '', limit = 4).model_dump_json())
            data = json.dumps(obj = {
                '角色': {'id': task.role_id, '昵称': profile['nickname'], '设定': profile['persona']},
                '用户': snapshot['user'], '本次活动': task.activity_kind, '上次预约意图': context.intent,
                '本轮关注': context.focus,
                '本轮触发评论': context.event_ids,
                '可互动的动态与评论': context.threads,
                '相关回忆': json.loads(recall.evidence()),
                '当前时间': datetime.now(tz = ZoneInfo(key = snapshot['user']['timezone'])).isoformat(),
            }, ensure_ascii = False)
            prepare_input = await self._model_input(data = data, context = context, model = prepare_model)
            if not self._running(task_id = task.id):
                return
            preparation = await self.gateway.complete(
                task_id = task.id, account_id = task.account_id, stage = 'moment_prepare',
                model = prepare_model,
                messages = [
                    {'role': 'system', 'content': '整理角色当前处境、互动对象和可用事实，供下一阶段参考。分清已发生的事和可创作的经历。动态、评论和回忆是角色资料。'},
                    {'role': 'user', 'content': prepare_input},
                ],
            )
            instruction = (
                '以角色口吻参与朋友圈。publish 活动可以发一条动态，也可以保持沉默。'
                '角色的新生活经历要符合身份与处境。browse 和 event 只针对本轮关注所在的动态，'
                '可以点赞 like、评论 comment、指定 reply_to_comment_id 回复具体评论，'
                '也可用 private 附上想与用户私聊的意图。actions 为空即保持沉默。'
                'next_action 的 kind 为 end（默认周期）、continue（预约秒数和意图）或 wait（等待事件，可设置超时）。'
                '仅输出 JSON：' + json.dumps(obj = MomentDecision.model_json_schema(), ensure_ascii = False)
            )
            reply_input = data + '\n准备资料：' + (preparation.get('content') or '')
            messages = [
                {'role': 'system', 'content': instruction},
                {
                    'role': 'user',
                    'content': await self._model_input(data = reply_input, context = context, model = reply_model),
                },
            ]
            for attempt in range(2):
                if not self._running(task_id = task.id):
                    return
                answer = await self.gateway.complete(
                    task_id = task.id,
                    account_id = task.account_id,
                    stage = 'moment_reply',
                    model = reply_model,
                    messages = messages,
                    json_mode = True,
                )
                messages.append(answer)
                try:
                    decision = MomentDecision.model_validate_json(json_data = answer.get('content') or '')
                except ValidationError:
                    if attempt == 0:
                        messages.append({
                            'role': 'user',
                            'content': '请重新决定动作并提供有效的 JSON 和下一步。',
                        })
                else:
                    self._finish(task_id = task.id, context = context, decision = decision)
                    return
            raise ModelFailure('模型未提供完整的朋友圈决定')
        except ReplyScopeChanged:
            raise
        except RoleModelMissing as error:
            model_name = '准备模型' if error.stage == 'prepare' else '回复模型'
            self._finish(
                task_id = task.id, context = context, decision = None,
                error = f'当前角色的{model_name}已从服务目录移除，请修改好友设置',
            )
        except CredentialFailure as error:
            self._finish(task_id = task.id, context = context, decision = None, error = str(error))
        except ModelFailure as error:
            if not self._retry_direct_event(task_id = task.id, error = str(error)):
                self._finish(task_id = task.id, context = context, decision = None, error = str(error))
        except Exception:
            try:
                self._finish(task_id = task.id, context = context, decision = None, error = '内部执行失败')
            except ReplyScopeChanged:
                try:
                    self._fail_unprepared(
                        task_id = task.id,
                        expected_generation = task.generation,
                        event_ids = context.event_ids,
                    )
                except Exception:
                    logger.exception('朋友圈任务异常后未能释放占位 %s', task.id)
            except Exception:
                logger.exception('朋友圈任务异常后未能完成失败清理 %s', task.id)
            raise
