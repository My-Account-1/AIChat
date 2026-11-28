"""回复任务认领、生成轮次与幂等发布。"""

import time
from uuid import UUID, uuid5

from sqlalchemy import and_, case, func, or_, select, update
from sqlalchemy.orm import Session

from aichat.adapters.request_scope import ReplyScopeChanged
from aichat.config import ChatOptions
from aichat.modules.activity.schedule import ActivitySchedule, cancel_wakes, role_slot_available
from aichat.modules.chat.conversations import (
    ChatStore,
    now_text,
)
from aichat.modules.chat.messages import Links, pending_messages
from aichat.modules.chat.reply_history import ReplyHistory, estimate_tokens, ready_inputs
from aichat.modules.groups.inputs import (
    CONTINUATION,
    DEFAULT_ACTIVITY,
    USER_DIRECT,
    inbox,
    input_rank,
    reply_order,
)
from aichat.modules.groups.relations import model_roster, shared_groups
from aichat.modules.groups.routing import GroupRouter, ensure_group_task
from aichat.modules.media.assets import resolve_asset
from aichat.modules.memory.scope import Access
from aichat.modules.schemas import DirectedBubble
from aichat.storage.activity import RetrievalCall
from aichat.storage.groups import GroupInput, GroupMember, GroupRoom
from aichat.storage.moments import MomentEvent
from aichat.storage.tables import (
    OPEN_REPLY_STATES,
    RUNNING_REPLY_STATES,
    Account,
    Appointment,
    Conversation,
    Message,
    ModelCall,
    ReplyRound,
    ReplyTask,
    Role,
    RoleName,
)


def autonomous_scene(*, task: ReplyTask, context: dict) -> str | None:
    """以实际进入当前阶段的输入区分真人回复与自主交流。"""
    input_ids = set(context['input_ids'])
    if not input_ids and 'published_scene' in context:
        return context['published_scene']
    human_input = any(
        message['id'] in input_ids and message['sender_kind'] == 'user'
        for message in context['messages']
    )
    return task.scene if task.autonomous and not human_input else None


class ReplyStore:
    """管理已入队任务与实际发布，复用会话投影与输入规则。"""

    def __init__(
        self, *, chat: ChatStore, options: ChatOptions, groups: GroupRouter, activity: ActivitySchedule,
    ) -> None:
        self.chat = chat
        self.database = chat.database
        self.options = options
        self.groups = groups
        self.activity = activity

    def recover(self) -> None:
        """保留已发布事实，对未完成回合重新组织；在途调用标记结果不确定。"""
        with self.database.session(write = True) as session:
            session.execute(
                statement = update(ModelCall)
                .where(ModelCall.status == 'calling')
                .values(status = 'uncertain', error = '服务重启时调用结果未确认')
            )
            session.execute(
                statement = update(RetrievalCall)
                .where(RetrievalCall.status == 'calling')
                .values(status = 'uncertain')
            )
            session.execute(
                statement = update(ReplyTask)
                .where(ReplyTask.status.in_(RUNNING_REPLY_STATES))
                .values(status = 'queued', protect_first = True)
            )
            self.activity.recover(session = session, now = time.time())

    def ready(self) -> list[ReplyTask]:
        now = time.time()
        priority = (
            select(func.min(input_rank()))
            .join(Message, Message.id == GroupInput.message_id)
            .where(
                GroupInput.group_id == ReplyTask.conversation_id,
                GroupInput.role_id == ReplyTask.role_id,
                GroupInput.handled_by.is_(None),
            )
            .correlate(ReplyTask)
            .scalar_subquery()
        )
        private_input = select(Message.id).join(Conversation, Conversation.id == Message.conversation_id).where(
            Message.conversation_id == ReplyTask.conversation_id,
            Message.sender_kind == 'user',
            Message.handled_by.is_(None),
            Conversation.role_id.is_not(None),
        ).correlate(ReplyTask).exists()
        group_input = select(GroupInput.message_id).join(Message, Message.id == GroupInput.message_id).where(
            GroupInput.group_id == ReplyTask.conversation_id,
            GroupInput.role_id == ReplyTask.role_id,
            GroupInput.handled_by.is_(None), Message.sender_kind == 'user',
        ).correlate(ReplyTask).exists()
        moment_input = select(MomentEvent.comment_id).where(
            ReplyTask.scene == 'moments',
            MomentEvent.role_id == ReplyTask.role_id,
            MomentEvent.user_input.is_(True),
            MomentEvent.handled.is_(False),
        ).correlate(ReplyTask).exists()
        unfrozen_moment_input = and_(ReplyTask.config_snapshot.is_(None), moment_input)
        direct_moment_input = and_(ReplyTask.autonomous.is_not(True), moment_input)
        scheduled_continuation = select(Appointment.id).where(
            Appointment.id == ReplyTask.wake_id,
            Appointment.status == 'scheduled',
            Appointment.decision['kind'].as_string().in_(('continue', 'wait')),
        ).correlate(ReplyTask).exists()
        resumed_timeout = and_(
            ReplyTask.config_snapshot.is_not(None),
            ReplyTask.manual_retry.is_(False),
            ReplyTask.trigger['kind'].as_string() == 'wait',
            ReplyTask.trigger['by_input'].as_boolean().is_(False),
        )
        with self.database.session() as session:
            return list(
                session.scalars(
                    statement = select(ReplyTask)
                    .where(
                        ReplyTask.status == 'queued',
                        or_(
                            ReplyTask.scene.is_(None),
                            ReplyTask.scene != 'moments',
                            ReplyTask.activity_after <= now,
                            unfrozen_moment_input,
                        ),
                        or_(
                            ReplyTask.claim_after <= now,
                            ReplyTask.manual_retry.is_(True),
                            private_input,
                            group_input,
                            unfrozen_moment_input,
                        ),
                    )
                    .order_by(
                        case(
                            (or_(private_input, priority == USER_DIRECT, direct_moment_input), USER_DIRECT),
                            (or_(scheduled_continuation, resumed_timeout), CONTINUATION),
                            else_ = func.coalesce(priority, DEFAULT_ACTIVITY),
                        ),
                        ReplyTask.created_at,
                    )
                )
            )

    def task(self, *, task_id: str) -> ReplyTask:
        with self.database.session() as session:
            return session.get(entity = ReplyTask, ident = task_id)

    def _eligible(self, *, session, task: ReplyTask) -> bool:
        room = session.get(entity = GroupRoom, ident = task.conversation_id)
        role = session.get(entity = Role, ident = task.role_id)
        if room is None:
            return role.state == 'active'
        member = session.get(entity = GroupMember, ident = (room.id, role.id))
        return room.state == 'active' and member.active and role.state != 'revoked'

    def permitted(self, *, task_id: str) -> bool:
        with self.database.session() as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            return task.status in OPEN_REPLY_STATES and self._eligible(session = session, task = task)

    def check_request(self, *, session: Session, task_id: str, generation: int) -> None:
        """供应商请求沿用发布前的资格和记忆版本。"""
        task = session.get(entity = ReplyTask, ident = task_id)
        self._require_round(session = session, task = task, generation = generation)

    def _require_round(self, *, session: Session, task: ReplyTask, generation: int) -> ReplyRound:
        """在提交事务中确定回合仍使用当前的成员资格和记忆范围。"""
        if (
            task.generation != generation or task.status not in OPEN_REPLY_STATES
            or not self._eligible(session = session, task = task)
        ):
            raise ReplyScopeChanged()
        role = session.get(entity = Role, ident = task.role_id)
        current = session.get(entity = ReplyRound, ident = (task.id, generation))
        if current.context['memory_revision'] != role.memory_revision:
            raise ReplyScopeChanged()
        return current

    def is_group(self, *, conversation_id: str) -> bool:
        with self.database.session() as session:
            return session.get(entity = GroupRoom, ident = conversation_id) is not None

    def ready_at(self, *, conversation_id: str, after: int = 0) -> float:
        with self.database.session() as session:
            first, last = session.execute(
                statement = select(
                    func.min(Message.received_at), func.max(Message.received_at)
                ).where(
                    Message.conversation_id == conversation_id,
                    Message.sender_kind == 'user',
                    Message.handled_by.is_(None),
                    Message.seq > after,
                )
            ).one()
            return (
                min(first + self.options.merge_max_seconds, last + self.options.quiet_seconds)
                if first is not None
                else time.time()
            )

    def claim(self, *, task_id: str, models: dict) -> bool:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task is None or task.status != 'queued':
                return False
            role = session.get(entity = Role, ident = task.role_id)
            if not role_slot_available(session = session, task = task) or not self._eligible(
                session = session, task = task,
            ):
                return False
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            if not self.activity.claim(
                session = session, task = task, room = room, role = role, now = time.time(),
            ):
                return False
            if task.config_snapshot is None:
                user = session.get(entity = Account, ident = task.account_id)
                common = shared_groups(session = session, role_id = role.id)
                task.config_snapshot = {
                    'role': role.config,
                    'role_id': role.id,
                    'user': {key: getattr(user, key) for key in ('id', 'nickname', 'timezone')},
                    'added_at': role.added_at,
                    'common_group_count': len(common),
                    'common_groups': common,
                    'aliases': list(
                        session.scalars(
                            statement = select(RoleName.name)
                            .where(RoleName.role_id == role.id)
                            .distinct()
                        )
                    ),
                    'models': models,
                }
            task.status = 'preparing'
            return True

    def context(
        self,
        *,
        task_id: str,
        priority_after: int | None = None,
        prepared_file_inputs: list[str] | None = None,
    ) -> dict:
        """完整输入优先占窗口，超出单轮的消息保留到下一任务。"""
        with self.database.session() as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            role = session.get(entity = Role, ident = task.role_id)
            member = session.get(entity = GroupMember, ident = (room.id, role.id)) if room else None
            scope = Access(
                role = role,
                conversation_id = task.conversation_id,
                cutoff = member.history_until if member else None,
            ).messages()
            incoming = (
                inbox(group_id = room.id, role_id = task.role_id)
                if room
                else pending_messages(conversation_id = task.conversation_id)
            )
            if room:
                incoming = incoming.order_by(*reply_order(priority_after = priority_after))
            ready = (
                incoming if prepared_file_inputs is None
                else ready_inputs(incoming = incoming, scope = scope, prepared = prepared_file_inputs)
            )
            pending = list(
                session.scalars(
                    statement = ready.order_by(Message.seq).limit(self.options.recent_token_budget)
                )
            )
            selected = []
            used = 0
            for row in pending:
                size = estimate_tokens(text = row.text)
                if selected and used + size > self.options.recent_token_budget:
                    break
                selected.append(row)
                used += size
            cutoff = max((row.seq for row in selected), default = task.input_until)
            input_ids = [row.id for row in selected]
            selected_ids = {row.id for row in selected}
            published = list(
                session.scalars(
                    statement = scope
                    .where(Message.task_id == task_id)
                    .order_by(Message.seq)
                )
            )
            provenance = {}
            if published:
                origin = session.get(entity = ReplyRound, ident = (task.id, published[-1].generation))
                provenance['published_scene'] = origin.context['autonomous_scene']
            # 重组和重启续接以本任务已经说过的话为准。
            selected.extend(published)
            selected_ids.update(row.id for row in published)
            used += sum(estimate_tokens(text = row.text) for row in published)
            recent = list(session.scalars(
                statement = scope
                .order_by(Message.seq.desc())
                .limit(self.options.recent_token_budget)
            ))
            history = ReplyHistory(session = session, scope = scope, candidates = selected + recent)
            for row in selected:
                used += history.reserve_quote(
                    message = row,
                    remaining = self.options.recent_token_budget - used,
                    selected_ids = selected_ids,
                )
            waiting = set(session.scalars(statement = incoming.order_by(None).where(
                Message.id.in_(row.id for row in recent),
            ).with_only_columns(Message.id)))
            if room:
                waiting.update(self.groups.unrouted_direct(session = session, room = room, role = role, rows = recent))
            for row in recent:
                if row.id in selected_ids or row.id in waiting:
                    continue
                size = estimate_tokens(text = row.text)
                if used + size > self.options.recent_token_budget:
                    break
                selected.append(row)
                selected_ids.add(row.id)
                used += size
                used += history.reserve_quote(
                    message = row,
                    remaining = self.options.recent_token_budget - used,
                    selected_ids = selected_ids,
                )
            selected.sort(key = lambda row: row.seq)
            previous = session.scalar(
                statement = select(ReplyRound)
                .where(ReplyRound.task_id == task_id, ReplyRound.reply.is_not(None))
                .order_by(ReplyRound.generation.desc())
                .limit(1)
            )
            observation = select(func.coalesce(func.max(Message.seq), 0)).where(
                Message.conversation_id == task.conversation_id
            )
            if not room:
                observation = observation.where(Message.sender_kind == 'user')
            observed = session.scalar(statement = observation)
            group = None
            if room:
                group = {
                    'id': room.id,
                    'title': room.title,
                    'members': model_roster(session = session, room = room, account_id = task.account_id),
                    'shared': room.shared,
                }
            return {
                **provenance,
                'conversation_id': task.conversation_id,
                'memory_revision': role.memory_revision,
                'snapshot': task.config_snapshot,
                'wake': self.activity.input_context(
                    session = session, task = task, memory_revision = role.memory_revision,
                ),
                **history.snapshot(rows = selected, include_notes = not (room and room.shared)),
                'group': group,
                'input_ids': input_ids,
                'input_until': cutoff,
                'observed_until': observed,
                'routed_until': room.routed_seq if room else None,
                'unpublished_reference': (
                    previous.reply['messages'][previous.published :]
                    if previous and previous.context['memory_revision'] == role.memory_revision else []
                ),
            }

    def begin_round(self, *, task_id: str, context: dict) -> int | None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status not in OPEN_REPLY_STATES:
                return None
            task.generation += 1
            task.input_until = context['input_until']
            task.observed_until = context['observed_until']
            task.status = 'preparing'
            if context['wake'] is not None:
                task.trigger = context['wake']
            session.add(
                instance = ReplyRound(task_id = task_id, generation = task.generation, context = context)
            )
            return task.generation

    def save_preparation(self, *, task_id: str, generation: int, preparation: str) -> None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            self._require_round(session = session, task = task, generation = generation).preparation = preparation

    def freeze_reply(self, *, task_id: str, generation: int, context: dict) -> bool:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            revision = session.get(entity = Role, ident = task.role_id).memory_revision
            if task.status != 'preparing' or revision != context['memory_revision']:
                return False
            task.status = 'replying'
            task.input_until = context['input_until']
            task.observed_until = context['observed_until']
            record = session.get(entity = ReplyRound, ident = (task_id, generation))
            record.context = context | {
                'routed_until': record.context['routed_until'],
                'autonomous_scene': autonomous_scene(task = task, context = context),
            }
            return True

    def save_reply(self, *, task_id: str, generation: int, reply: dict) -> None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            self._require_round(session = session, task = task, generation = generation).reply = reply
            if task.status == 'replying':
                task.status = 'publishing'

    def _interrupted(
        self, *, session: Session, task: ReplyTask, round_record: ReplyRound, index: int,
    ) -> bool:
        """在合成和发布前使用同一个气泡打断规则。"""
        room = session.get(entity = GroupRoom, ident = task.conversation_id)
        if room:
            interrupted = self.groups.interrupted(
                session = session,
                group_id = room.id,
                role_id = task.role_id,
                after = round_record.context['routed_until'],
                seen = {message['id'] for message in round_record.context['messages']},
                opening = self.activity.searching(session = session, task = task),
            )
        else:
            interrupted = (
                session.scalar(
                    statement = select(Message.id)
                    .where(
                        Message.conversation_id == task.conversation_id,
                        Message.sender_kind == 'user',
                        Message.seq > task.observed_until,
                    )
                    .limit(1)
                )
                is not None
            )
        if interrupted and not (index == 0 and task.protect_first):
            task.protect_first = True
            return True
        return False

    def before_voice(self, *, task_id: str, generation: int, index: int) -> str | None:
        """等待过的气泡先确认仍需要合成。"""
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status != 'publishing' or not self._eligible(session = session, task = task):
                return 'paused'
            record = self._require_round(session = session, task = task, generation = generation)
            if self._interrupted(session = session, task = task, round_record = record, index = index):
                return 'reorganize'
        return None

    def publish(
        self, *, task_id: str, generation: int, index: int, text: str | DirectedBubble,
        voice_id: str | None = None,
    ) -> str:
        """检查打断、保存气泡和同步事件在同一认领事务完成。"""
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            role = session.get(entity = Role, ident = task.role_id)
            if task.status != 'publishing' or not self._eligible(session = session, task = task):
                return 'paused'
            round_record = self._require_round(session = session, task = task, generation = generation)
            message_id = str(uuid5(namespace = UUID(task_id), name = f'{generation}:{index}'))
            if session.scalar(statement = select(Message.id).where(Message.id == message_id)):
                return 'published'
            if self._interrupted(session = session, task = task, round_record = round_record, index = index):
                return 'reorganize'
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            links = Links()
            bubble = text if isinstance(text, DirectedBubble) else None
            asset = None
            if bubble and bubble.sticker_id:
                from aichat.modules.accounts import AccountError

                try:
                    candidate = resolve_asset(
                        session = session,
                        database = self.database,
                        account_id = task.account_id,
                        asset_id = str(bubble.sticker_id),
                    )
                    if candidate.kind == 'sticker':
                        asset = candidate
                except AccountError:
                    pass
                if asset is None and not bubble.text.strip():
                    round_record.published = max(round_record.published, index + 1)
                    return 'skipped'
            elif voice_id:
                asset = resolve_asset(
                    session = session,
                    database = self.database,
                    account_id = task.account_id,
                    asset_id = voice_id,
                )
            text = bubble.text if bubble else text
            nickname = task.config_snapshot['role']['nickname']
            if room:
                roster = model_roster(session = session, room = room, account_id = task.account_id)
                names = {item['id']: item['name'] for item in roster}
                member = session.get(entity = GroupMember, ident = (room.id, role.id))
                nickname = member.nickname or nickname
                if bubble:
                    reference = str(bubble.reference_id) if bubble.reference_id else None
                    if (
                        reference
                        and session.scalar(
                            statement = select(Message.id).where(
                                Message.id == reference,
                                Message.conversation_id == room.id,
                            )
                        )
                        is None
                    ):
                        reference = None
                    nudge = str(bubble.nudge_target_id) if bubble.nudge_target_id else None
                    if nudge and (nudge not in names or nudge == role.id):
                        round_record = session.get(entity = ReplyRound, ident = (task_id, generation))
                        round_record.published = max(round_record.published, index + 1)
                        return 'skipped'
                    links = Links(
                        mentioned = frozenset(str(item) for item in bubble.mentioned_ids)
                        & (names.keys() - {role.id}),
                        reference = reference,
                        nudge = nudge,
                    )
                    text = f'拍了拍{names[nudge]}' if nudge else bubble.text
                member.last_spoke = time.time()
            message = Message(
                id = message_id,
                account_id = task.account_id,
                conversation_id = task.conversation_id,
                sender_id = role.id,
                sender_kind = 'role',
                sender_name = nickname,
                kind = 'nudge' if links.nudge else asset.kind if asset else 'text',
                nudge_target_id = links.nudge,
                text = text,
                created_at = now_text(),
                received_at = time.time(),
                task_id = task_id,
                generation = generation,
                bubble_index = index,
            )
            self.chat.publish_message(
                session = session, message = message, links = links, asset = asset,
                include_notes = room is None or not room.shared,
            )
            self.activity.published(session = session, task = task)
            round_record.published = max(round_record.published, index + 1)
            self._consume_inputs(session = session, task = task, room = room, round_record = round_record)
            task.protect_first = False
            self.chat.emit_conversation(session = session, conversation_id = task.conversation_id)
            return 'published'

    @staticmethod
    def _consume_inputs(
        *, session: Session, task: ReplyTask, room: GroupRoom | None, round_record: ReplyRound,
    ) -> None:
        """发布或完成该轮时结算实际采用的输入，后续重组可以读取原文但不会再次领取。"""
        input_ids = round_record.context['input_ids']
        if room:
            statement = update(GroupInput).where(
                GroupInput.group_id == room.id,
                GroupInput.role_id == task.role_id,
                GroupInput.message_id.in_(input_ids),
                GroupInput.handled_by.is_(None),
            )
        else:
            statement = update(Message).where(
                Message.conversation_id == task.conversation_id,
                Message.sender_kind == 'user',
                Message.id.in_(input_ids),
                Message.handled_by.is_(None),
            )
        session.execute(statement = statement.values(handled_by = task.id))

    def complete(self, *, task_id: str, generation: int, decision: dict) -> None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            round_record = self._require_round(session = session, task = task, generation = generation)
            task.status = 'done'
            spoke = session.scalar(
                statement = select(Message.id).where(Message.task_id == task.id).limit(1),
            ) is not None
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            self._consume_inputs(session = session, task = task, room = room, round_record = round_record)
            if room:
                member = session.get(entity = GroupMember, ident = (room.id, task.role_id))
                if member.failed_task_id is not None:
                    member.failed_task_id = None
                    self.chat.emit_conversation(session = session, conversation_id = room.id)
                member.silent_until = (
                    0 if spoke else time.time() + self.groups.options.silence_seconds
                )
                member.waiting = decision['kind'] == 'wait'
                remaining = inbox(group_id = room.id, role_id = task.role_id)
            else:
                conversation = session.get(entity = Conversation, ident = task.conversation_id)
                if conversation.failed_task_id is not None:
                    conversation.failed_task_id = None
                    self.chat.emit_conversation(session = session, conversation_id = conversation.id)
                remaining = pending_messages(conversation_id = task.conversation_id)
            pending = session.scalar(statement = remaining.limit(1))
            self.activity.finish(
                session = session, task = task, decision = decision, spoke = spoke, pending = pending is not None,
                memory_revision = round_record.context['memory_revision'],
            )
            if room:
                ensure_group_task(session = session, group_id = room.id, role_id = task.role_id)
            else:
                self.chat.ensure_task(
                    session = session,
                    conversation = session.get(entity = Conversation, ident = task.conversation_id),
                )

    def fail(
        self,
        *,
        task_id: str,
        generation: int | None = None,
        expected_generation: int | None = None,
        message: str = '回复暂未完成，请重试',
    ) -> None:
        """记录任务失败，向会话同步可以展示的错误。"""
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task is None or task.status not in RUNNING_REPLY_STATES:
                return
            if generation is not None:
                self._require_round(session = session, task = task, generation = generation)
            elif expected_generation is not None and task.generation != expected_generation:
                return
            task.status = 'failed'
            member = session.get(entity = GroupMember, ident = (task.conversation_id, task.role_id))
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            task.error = message
            spoke = session.scalar(
                statement = select(Message.id).where(Message.task_id == task.id).limit(1),
            ) is not None
            self.activity.finish(session = session, task = task, decision = None, spoke = spoke, pending = False)
            if room is not None:
                cancel_wakes(session = session, conversation_id = task.conversation_id, role_id = task.role_id)
                member.failed_task_id = task.id
            else:
                cancel_wakes(session = session, conversation_id = task.conversation_id)
                conversation = session.get(entity = Conversation, ident = task.conversation_id)
                conversation.failed_task_id = task.id
            self.chat.emit_conversation(session = session, conversation_id = task.conversation_id)
