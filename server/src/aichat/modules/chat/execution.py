"""聊天任务的执行、重组与发布节奏。"""

import asyncio
import logging
import random
import time

from aichat.adapters.chat_completions import ModelFailure
from aichat.adapters.credentials import CredentialFailure
from aichat.adapters.request_scope import ReplyScopeChanged, guard_requests
from aichat.config import Settings
from aichat.modules.chat.tasks import ReplyStore, autonomous_scene
from aichat.modules.chat.replies import ReplyEngine
from aichat.modules.moments.activities import MomentActivity
from aichat.modules.schemas import DirectedBubble
from aichat.modules.sync import LiveSignals

logger = logging.getLogger(__name__)


class ReplyWorker:
    """同角色串行、不同角色受控并发；任务输入始终留在数据库中。"""

    def __init__(
        self, *, store: ReplyStore, engine: ReplyEngine, settings: Settings, signals: LiveSignals,
        moments: MomentActivity,
    ) -> None:
        self.store = store
        self.engine = engine
        self.settings = settings
        self.signals = signals
        self.moments = moments
        self.models = {model.id: model.model_dump(mode = 'json') for model in settings.models}
        self.running: dict[str, tuple[str, asyncio.Task]] = {}

    async def serve(self) -> None:
        self.store.recover()
        self.moments.recover(now = time.time())
        try:
            while True:
                self.store.groups.route_due()
                for task_id, (_, task) in list(self.running.items()):
                    if task.done():
                        self.running.pop(task_id)
                        error = task.exception()
                        if error is not None:
                            logger.error('回复任务执行失败', exc_info = error)
                busy_roles = {role_id for role_id, _ in self.running.values()}
                self.store.activity.pump(now = time.time(), busy_roles = busy_roles)
                self.moments.pump(now = time.time())
                for task in self.store.ready():
                    if len(self.running) >= self.settings.chat.max_parallel_roles:
                        break
                    if task.role_id in busy_roles:
                        continue
                    if task.scene == 'moments':
                        if not self.moments.claim(task_id = task.id, models = self.models, now = time.time()):
                            continue
                        execute = self.moments.execute
                    else:
                        if not self.store.is_group(conversation_id = task.conversation_id) and (
                            self.store.ready_at(conversation_id = task.conversation_id) > time.time()
                        ):
                            continue
                        if not self.store.claim(task_id = task.id, models = self.models):
                            continue
                        execute = self.execute
                    self.running[task.id] = (
                        task.role_id,
                        asyncio.create_task(coro = execute(task_id = task.id)),
                    )
                    busy_roles.add(task.role_id)
                await asyncio.sleep(delay = self.settings.chat.poll_seconds)
        finally:
            tasks = [task for _, task in self.running.values()]
            self.running.clear()
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions = True)

    async def merge(self, *, task_id: str, after: int) -> None:
        conversation_id = self.store.task(task_id = task_id).conversation_id
        group = self.store.is_group(conversation_id = conversation_id)
        while self.store.permitted(task_id = task_id):
            deadline = (
                self.store.groups.deadline(group_id = conversation_id)
                if group
                else (self.store.ready_at(conversation_id = conversation_id, after = after))
            )
            delay = deadline - time.time()
            if delay <= 0:
                if group:
                    self.store.groups.route(group_id = conversation_id)
                return
            await asyncio.sleep(delay = min(delay, self.settings.chat.poll_seconds))

    async def execute(self, *, task_id: str) -> None:
        while True:
            try:
                await self._execute(task_id = task_id)
                return
            except ReplyScopeChanged:
                continue

    async def _execute(self, *, task_id: str) -> None:
        task = None
        claimed_generation = None
        generation = None
        priority_after = None

        try:
            while self.store.permitted(task_id = task_id):
                if task is None:
                    task = self.store.task(task_id = task_id)
                    claimed_generation = task.generation
                    group = self.store.is_group(conversation_id = task.conversation_id)
                context = self.store.context(task_id = task_id, priority_after = priority_after)
                interrupt_after = context['routed_until']
                billing_context = context
                generation = self.store.begin_round(task_id = task_id, context = context)
                if generation is None:
                    return
                with guard_requests(
                    task_id = task_id,
                    check = lambda session, round_number = generation: self.store.check_request(
                        session = session, task_id = task_id, generation = round_number,
                    ),
                    autonomous_scene = lambda: autonomous_scene(task = task, context = billing_context),
                ):
                    prepared = context
                    preparation = await self.engine.prepare(
                        task_id = task_id, account_id = task.account_id, context = prepared,
                    )
                    if not self.store.permitted(task_id = task_id):
                        return
                    latest = self.store.context(task_id = task_id, priority_after = priority_after)
                    if latest['memory_revision'] != context['memory_revision']:
                        continue
                    if latest['observed_until'] > context['observed_until']:
                        await self.merge(task_id = task_id, after = context['observed_until'])
                        latest = self.store.context(task_id = task_id, priority_after = priority_after)
                        if latest['memory_revision'] != context['memory_revision']:
                            continue
                        prepared = latest
                        billing_context = prepared
                        preparation = await self.engine.prepare(
                            task_id = task_id,
                            account_id = task.account_id,
                            context = prepared,
                            previous = preparation,
                        )
                    if not self.store.permitted(task_id = task_id):
                        return
                    reply_context = self.store.context(
                        task_id = task_id,
                        priority_after = priority_after,
                        prepared_file_inputs = self.engine.prepared_file_inputs(context = prepared),
                    )
                    if reply_context['memory_revision'] != context['memory_revision']:
                        continue
                    context = reply_context
                    billing_context = context
                    self.store.save_preparation(
                        task_id = task_id, generation = generation, preparation = preparation.text
                    )
                    if not self.store.freeze_reply(task_id = task_id, generation = generation, context = context):
                        continue
                    if not group:
                        self.signals.set_typing(
                            account_id = task.account_id,
                            conversation_id = task.conversation_id,
                            active = True,
                        )
                    reply = await self.engine.reply(
                        task_id = task_id,
                        account_id = task.account_id,
                        context = context,
                        preparation = preparation,
                    )
                    self.store.save_reply(
                        task_id = task_id, generation = generation, reply = reply.model_dump(mode = 'json')
                    )
                    reorganize = False
                    for index, text in enumerate(reply.messages):
                        if index:
                            options = self.settings.chat
                            delay = max(
                                options.bubble_min_seconds,
                                min(
                                    options.bubble_max_seconds,
                                    options.bubble_base_seconds
                                    + len(text.text if isinstance(text, DirectedBubble) else text)
                                    * options.bubble_per_character
                                    + random.gauss(mu = 0, sigma = options.bubble_jitter_seconds),
                                ),
                            )
                            await asyncio.sleep(delay = delay)
                        if not self.store.permitted(task_id = task_id):
                            return
                        voice = None
                        if isinstance(text, DirectedBubble) and text.voice:
                            gate = self.store.before_voice(task_id = task_id, generation = generation, index = index)
                            if gate == 'paused':
                                return
                            if gate == 'reorganize':
                                reorganize = True
                                break
                            voice = await self.engine.media.voice(
                                task_id = task.id, account_id = task.account_id,
                                role = context['snapshot']['role'], text = text.text,
                            )
                        try:
                            result = self.store.publish(
                                task_id = task_id, generation = generation, index = index, text = text,
                                voice_id = voice['id'] if voice else None,
                            )
                        finally:
                            if voice:
                                self.engine.media.assets.discard_unpublished(asset_id = voice['id'])
                        if result == 'paused':
                            return
                        if result == 'reorganize':
                            reorganize = True
                            break
                    if reorganize:
                        priority_after = interrupt_after
                        self.signals.set_typing(
                            account_id = task.account_id,
                            conversation_id = task.conversation_id,
                            active = False,
                        )
                        await self.merge(task_id = task_id, after = context['observed_until'])
                        continue
                    self.store.complete(
                        task_id = task_id, generation = generation, decision = reply.next_action.model_dump(),
                    )
                    return
        except CredentialFailure as error:
            self.store.fail(task_id = task_id, generation = generation, message = str(error))
        except ModelFailure as error:
            self.store.fail(task_id = task_id, generation = generation, message = str(error))
        except asyncio.CancelledError:
            raise
        except ReplyScopeChanged:
            raise
        except Exception:
            expected = generation if generation is not None else claimed_generation
            try:
                self.store.fail(task_id = task_id, expected_generation = expected)
            except Exception:
                logger.exception('回复任务异常后未能标记失败 %s', task_id)
            raise
        finally:
            if task is not None:
                self.signals.set_typing(
                    account_id = task.account_id, conversation_id = task.conversation_id, active = False,
                )
