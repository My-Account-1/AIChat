"""回复任务认领、生成轮次与幂等发布。"""

import math
import time
from uuid import UUID, uuid4, uuid5

from sqlalchemy import func, select, update

from aichat.config import ChatOptions
from aichat.modules.chat.conversations import (
    ACTIVE,
    ChatStore,
    message_payload,
    now_text,
    pending_messages,
)
from aichat.modules.sync import emit
from aichat.storage.tables import (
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

    def __init__(self, *, chat: ChatStore, options: ChatOptions) -> None:
        self.chat = chat
        self.database = chat.database
        self.options = options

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
                .where(ReplyTask.status.in_(('preparing', 'replying', 'publishing')))
                .values(status = 'queued', protect_first = True)
            )

    def ready(self) -> list[ReplyTask]:
        with self.database.session() as session:
            return list(
                session.scalars(
                    statement = select(ReplyTask)
                    .where(ReplyTask.status == 'queued')
                    .order_by(ReplyTask.created_at)
                )
            )

    def task(self, *, task_id: str) -> ReplyTask:
        with self.database.session() as session:
            return session.get(entity = ReplyTask, ident = task_id)

    def permitted(self, *, task_id: str) -> bool:
        with self.database.session() as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            return (
                task.status in ACTIVE
                and session.get(entity = Role, ident = task.role_id).state == 'active'
            )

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
            if task.status != 'queued' or role.state != 'active':
                return False
            if task.config_snapshot is None:
                user = session.get(entity = Account, ident = task.account_id)
                task.config_snapshot = {
                    'role': role.config,
                    'role_id': role.id,
                    'user': {key: getattr(user, key) for key in ('id', 'nickname', 'timezone')},
                    'added_at': role.added_at,
                    'common_group_count': 0,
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
            pending = list(
                session.scalars(
                    statement = pending_messages(conversation_id = task.conversation_id)
                    .order_by(Message.seq)
                    .limit(self.options.recent_token_budget)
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
                if row.id in selected_ids or (row.sender_kind == 'user' and row.seq > cutoff):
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
            observed = session.scalar(
                statement = select(func.coalesce(func.max(Message.seq), 0)).where(
                    Message.conversation_id == task.conversation_id, Message.sender_kind == 'user'
                )
            )
            return {
                'snapshot': task.config_snapshot,
                'messages': [message_payload(row) for row in selected],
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
            if task.status not in ACTIVE:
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

    def publish(self, *, task_id: str, generation: int, index: int, text: str) -> str:
        """检查打断、保存气泡和同步事件在同一认领事务完成。"""
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            role = session.get(entity = Role, ident = task.role_id)
            if task.status != 'publishing' or role.state != 'active':
                return 'paused'
            message_id = str(uuid5(namespace = UUID(task_id), name = f'{generation}:{index}'))
            if session.scalar(statement = select(Message.id).where(Message.id == message_id)):
                return 'published'
            new_input = session.scalar(
                statement = select(Message.id)
                .where(
                    Message.conversation_id == task.conversation_id,
                    Message.sender_kind == 'user',
                    Message.seq > task.observed_until,
                )
                .limit(1)
            )
            if new_input is not None and not (index == 0 and task.protect_first):
                task.protect_first = True
                return 'reorganize'
            message = Message(
                id = message_id,
                account_id = task.account_id,
                conversation_id = task.conversation_id,
                sender_id = role.id,
                sender_kind = 'role',
                sender_name = task.config_snapshot['role']['nickname'],
                text = text,
                created_at = now_text(),
                received_at = time.time(),
                task_id = task_id,
                generation = generation,
                bubble_index = index,
            )
            session.add(instance = message)
            session.flush()
            emit(
                session = session,
                account_id = task.account_id,
                kind = 'message.upsert',
                entity_id = message_id,
                payload = message_payload(message),
            )
            round_record = session.get(entity = ReplyRound, ident = (task_id, generation))
            round_record.published = max(round_record.published, index + 1)
            task.protect_first = False
            self.chat.emit_conversation(session = session, conversation_id = task.conversation_id)
            return 'published'

    def complete(self, *, task_id: str, decision: dict) -> None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status not in ACTIVE:
                return
            task.status = 'done'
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
            pending = session.scalar(
                statement = pending_messages(conversation_id = task.conversation_id).limit(1)
            )
            due_at = (
                time.time() + decision['delay_seconds']
                if decision['kind'] != 'end' and decision.get('delay_seconds') else None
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
            self.chat.ensure_task(
                session = session,
                conversation = session.get(entity = Conversation, ident = task.conversation_id),
            )

    def fail(self, *, task_id: str, error: str) -> None:
        with self.database.session(write = True) as session:
            task = session.get(entity = ReplyTask, ident = task_id)
            if task.status not in ACTIVE:
                return
            task.status = 'failed'
            task.error = error
            session.get(entity = Conversation, ident = task.conversation_id).reply_error = (
                '回复暂未完成，请重试'
            )
            self.chat.emit_conversation(session = session, conversation_id = task.conversation_id)
