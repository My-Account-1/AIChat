"""回复任务认领、生成轮次与幂等发布。"""

import math
import time
from uuid import UUID, uuid4, uuid5

from sqlalchemy import func, select, update

from aichat.config import ChatOptions, GroupOptions
from aichat.modules.chat.conversations import (
    ChatStore,
    now_text,
    pending_messages,
)
from aichat.modules.chat.messages import Links, message_payloads
from aichat.modules.groups.relations import model_roster, shared_groups
from aichat.modules.groups.routing import GroupRouter, ensure_group_task, inbox
from aichat.modules.media.assets import resolve_asset
from aichat.modules.schemas import DirectedBubble
from aichat.storage.groups import GroupInput, GroupMember, GroupRoom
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
    TaskInput,
)


def estimate_tokens(*, text: str) -> int:
    """近期窗口采用中英文估算，实际计费使用供应商用量。"""
    return math.ceil(sum(1 if ord(character) > 127 else 0.35 for character in text))


class ReplyStore:
    """管理已入队任务与实际发布，复用会话投影与输入规则。"""

    def __init__(
        self, *, chat: ChatStore, options: ChatOptions, groups: GroupRouter | None = None
    ) -> None:
        self.chat = chat
        self.database = chat.database
        self.options = options
        self.groups = groups or GroupRouter(database = self.database, options = GroupOptions())

    def recover(self) -> None:
        """保留已发布事实，对未完成回合重新组织；在途调用标记结果不确定。"""
        with self.database.session(write = True) as session:
            session.execute(
                statement = update(ModelCall)
                .where(ModelCall.status == 'calling')
                .values(status = 'uncertain', error = '服务重启时调用结果未确认')
            )
            session.execute(
                statement = update(ReplyTask)
                .where(ReplyTask.status.in_(RUNNING_REPLY_STATES))
                .values(status = 'queued', protect_first = True)
            )

    def ready(self) -> list[ReplyTask]:
        priority = (
            select(func.min(GroupInput.priority))
            .where(
                GroupInput.group_id == ReplyTask.conversation_id,
                GroupInput.role_id == ReplyTask.role_id,
                GroupInput.handled_by.is_(None),
            )
            .correlate(ReplyTask)
            .scalar_subquery()
        )
        with self.database.session() as session:
            return list(
                session.scalars(
                    statement = select(ReplyTask)
                    .where(ReplyTask.status == 'queued')
                    .order_by(func.coalesce(priority, 0), ReplyTask.created_at)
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
            role = session.get(entity = Role, ident = task.role_id)
            if task.status != 'queued' or not self._eligible(session = session, task = task):
                return False
            running = session.scalar(
                statement = select(ReplyTask.id)
                .where(
                    ReplyTask.role_id == task.role_id,
                    ReplyTask.status.in_(RUNNING_REPLY_STATES),
                )
                .limit(1)
            )
            if running is not None:
                return False
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            if room and self.groups.discard_expired(session = session, task = task):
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

    def context(self, *, task_id: str) -> dict:
        """完整输入优先占窗口，超出单轮的消息保留到下一任务。"""
        with self.database.session() as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            incoming = (
                inbox(group_id = room.id, role_id = task.role_id)
                if room
                else pending_messages(conversation_id = task.conversation_id)
            )
            pending = list(
                session.scalars(
                    statement = incoming.order_by(Message.seq).limit(self.options.recent_token_budget)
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
            cutoff = selected[-1].seq if selected else task.input_until
            selected_ids = {row.id for row in selected}
            published = list(
                session.scalars(
                    statement = select(Message)
                    .where(Message.task_id == task_id)
                    .order_by(Message.seq)
                )
            )
            # 重组和重启续接以本任务已经说过的话为准。
            selected.extend(published)
            selected_ids.update(row.id for row in published)
            used += sum(estimate_tokens(text = row.text) for row in published)
            recent = session.scalars(
                statement = select(Message)
                .where(Message.conversation_id == task.conversation_id)
                .order_by(Message.seq.desc())
                .limit(self.options.recent_token_budget)
            )
            for row in recent:
                if row.id in selected_ids or (
                    not room and row.sender_kind == 'user' and row.seq > cutoff
                ):
                    continue
                size = estimate_tokens(text = row.text)
                if used + size > self.options.recent_token_budget:
                    break
                selected.append(row)
                used += size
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
                }
            return {
                'snapshot': task.config_snapshot,
                'messages': message_payloads(session = session, rows = selected),
                'group': group,
                'input_ids': [row.id for row in pending if row.seq <= cutoff],
                'input_until': cutoff,
                'observed_until': observed,
                'unpublished_reference': (
                    previous.reply['messages'][previous.published :] if previous else []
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
            session.add(
                instance = ReplyRound(task_id = task_id, generation = task.generation, context = context)
            )
            for message_id in context['input_ids']:
                session.add(
                    instance = TaskInput(
                        task_id = task_id, generation = task.generation, message_id = message_id
                    )
                )
            return task.generation

    def save_preparation(self, *, task_id: str, generation: int, preparation: str) -> None:
        with self.database.session(write = True) as session:
            session.get(entity = ReplyRound, ident = (task_id, generation)).preparation = preparation

    def freeze_reply(self, *, task_id: str, generation: int, context: dict) -> None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status != 'preparing':
                return
            task.status = 'replying'
            task.input_until = context['input_until']
            task.observed_until = context['observed_until']
            session.get(entity = ReplyRound, ident = (task_id, generation)).context = context
            for message_id in context['input_ids']:
                session.merge(
                    instance = TaskInput(
                        task_id = task_id, generation = generation, message_id = message_id
                    )
                )

    def save_reply(self, *, task_id: str, generation: int, reply: dict) -> None:
        with self.database.session(write = True) as session:
            session.get(entity = ReplyRound, ident = (task_id, generation)).reply = reply
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status == 'replying':
                task.status = 'publishing'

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
            message_id = str(uuid5(namespace = UUID(task_id), name = f'{generation}:{index}'))
            if session.scalar(statement = select(Message.id).where(Message.id == message_id)):
                return 'published'
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            if room:
                interrupted = self.groups.interrupted(
                    session = session,
                    group_id = room.id,
                    role_id = role.id,
                    after = task.observed_until,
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
                return 'reorganize'
            links = Links()
            bubble = text if isinstance(text, DirectedBubble) else None
            asset = None
            if bubble and bubble.sticker_id:
                from aichat.modules.accounts import AccountError

                try:
                    candidate = resolve_asset(session = session, account_id = task.account_id, asset_id = str(bubble.sticker_id))
                    if candidate.kind == 'sticker':
                        asset = candidate
                except AccountError:
                    pass
                if asset is None and not bubble.text:
                    round_record = session.get(entity = ReplyRound, ident = (task_id, generation))
                    round_record.published = max(round_record.published, index + 1)
                    return 'skipped'
            elif voice_id:
                asset = resolve_asset(session = session, account_id = task.account_id, asset_id = voice_id)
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
            self.chat.publish_message(session = session, message = message, links = links, asset = asset)
            round_record = session.get(entity = ReplyRound, ident = (task_id, generation))
            round_record.published = max(round_record.published, index + 1)
            task.protect_first = False
            self.chat.emit_conversation(session = session, conversation_id = task.conversation_id)
            return 'published'

    def complete(self, *, task_id: str, decision: dict) -> None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status not in OPEN_REPLY_STATES:
                return
            task.status = 'done'
            room = session.get(entity = GroupRoom, ident = task.conversation_id)
            if room:
                round_record = session.get(entity = ReplyRound, ident = (task_id, task.generation))
                session.execute(
                    statement = update(GroupInput)
                    .where(
                        GroupInput.group_id == room.id,
                        GroupInput.role_id == task.role_id,
                        GroupInput.message_id.in_(round_record.context['input_ids']),
                        GroupInput.handled_by.is_(None),
                    )
                    .values(handled_by = task_id)
                )
                member = session.get(entity = GroupMember, ident = (room.id, task.role_id))
                spoke = session.scalar(
                    statement = select(Message.id).where(Message.task_id == task.id).limit(1)
                )
                member.silent_until = (
                    0 if spoke else time.time() + self.groups.options.silence_seconds
                )
                member.waiting = decision['kind'] == 'wait'
                remaining = inbox(group_id = room.id, role_id = task.role_id)
            else:
                session.execute(
                    statement = update(Message)
                    .where(
                        Message.conversation_id == task.conversation_id,
                        Message.sender_kind == 'user',
                        Message.seq <= task.input_until,
                        Message.handled_by.is_(None),
                    )
                    .values(handled_by = task_id)
                )
                remaining = pending_messages(conversation_id = task.conversation_id)
            pending = session.scalar(statement = remaining.limit(1))
            due_at = (
                time.time() + decision['delay_seconds']
                if decision['kind'] != 'end' and decision.get('delay_seconds')
                else None
            )
            session.add(
                instance = Appointment(
                    id = str(uuid4()),
                    account_id = task.account_id,
                    role_id = task.role_id,
                    conversation_id = task.conversation_id,
                    task_id = task_id,
                    decision = decision,
                    due_at = due_at,
                    status = 'cancelled' if pending else 'scheduled',
                )
            )
            if room:
                ensure_group_task(session = session, group_id = room.id, role_id = task.role_id)
            else:
                self.chat.ensure_task(
                    session = session,
                    conversation = session.get(entity = Conversation, ident = task.conversation_id),
                )

    def fail(self, *, task_id: str, error: str) -> None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status not in OPEN_REPLY_STATES:
                return
            task.status = 'failed'
            task.error = error
            session.get(entity = Conversation, ident = task.conversation_id).reply_error = (
                '回复暂未完成，请重试'
            )
            self.chat.emit_conversation(session = session, conversation_id = task.conversation_id)
