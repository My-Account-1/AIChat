"""角色能力控制媒体解释，正式原文和派生内容分别保存。"""

import asyncio
import base64
import json
import logging
import math
import time
from contextlib import AsyncExitStack, asynccontextmanager
from datetime import UTC, datetime
from decimal import Decimal
from io import BytesIO
from pathlib import Path
from uuid import uuid4
from weakref import WeakValueDictionary

import httpx
from PIL import Image, ImageOps
from sqlalchemy import select, update

from aichat.adapters.chat_completions import CompletionGateway, ModelFailure
from aichat.adapters.credentials import BoundKey, CredentialFailure, Credentials
from aichat.adapters.media import MediaFailure, MediaGateway
from aichat.adapters.request_scope import ReplyScopeChanged, admit_call, check_reply_scope
from aichat.config import PLAIN_FORMATS, ModelService, Settings
from aichat.modules.accounts import AccountError
from aichat.modules.chat.access import message_delivery
from aichat.modules.media.assets import Assets, attached, sticker_event
from aichat.modules.memory.text import HAN, terms
from aichat.modules.sync import emit
from aichat.storage.media import Asset, IndexDirty, MediaCall, MediaNote, MessageAsset
from aichat.storage.tables import Conversation, ConversationKind, Message

logger = logging.getLogger(__name__)
PROVIDER_ERRORS = (httpx.HTTPError, MediaFailure, CredentialFailure, ValueError)


def frames(*, path: Path, maximum: int) -> list[dict]:
    """在动画全程均匀取帧，模型使用尺寸有限的 JPEG。"""
    blocks = []
    with Image.open(fp = path) as image:
        count = getattr(image, 'n_frames', 1)
        selected = min(count, maximum)
        for number in range(selected):
            image.seek(round(number * (count - 1) / max(1, selected - 1)))
            rgba = ImageOps.exif_transpose(image).convert('RGBA')
            rgba.thumbnail((1280, 1280))
            rgb = Image.new(mode = 'RGB', size = rgba.size, color = 'white')
            rgb.paste(rgba, mask = rgba.getchannel('A'))
            with BytesIO() as output:
                rgb.save(output, format = 'JPEG', quality = 82)
                encoded = base64.b64encode(output.getvalue()).decode('ascii')
            blocks.append(
                {'type': 'image_url', 'image_url': {'url': 'data:image/jpeg;base64,' + encoded}}
            )
    return blocks


def text_block(value: str) -> dict:
    return {'type': 'text', 'text': value}


class MediaProcessor:
    """同一入口为准备、回复和素材自动标注解释附件。"""

    def __init__(
        self,
        *,
        assets: Assets,
        settings: Settings,
        gateway: MediaGateway,
        credentials: Credentials,
        completions: CompletionGateway,
    ):
        self.assets = assets
        self.database = assets.database
        self.options = settings.media
        self.annotation_model = settings.sticker_model()
        sponsor = settings.credentials.public_sticker_account_id
        self.public_sticker_account = str(sponsor) if sponsor is not None else None
        self.gateway = gateway
        self.credentials = credentials
        self.completions = completions
        self.stt = {service.id: service for service in self.options.speech_to_text}
        self.tts = {service.id: service for service in self.options.text_to_speech}
        self.locks = [asyncio.Lock() for _ in range(32)]
        self._document_locks: WeakValueDictionary[tuple[str, str], asyncio.Lock] = WeakValueDictionary()

    @asynccontextmanager
    async def usage(
        self,
        *,
        account_id: str,
        task_id: str,
        asset_id: str | None,
        operation: str,
        supplier: str,
        price: dict,
        key: BoundKey,
    ):
        call_id = str(uuid4())
        with self.database.session(write = True) as session:
            admit_call(
                session = session,
                record = MediaCall(
                    id = call_id,
                    account_id = account_id,
                    task_id = task_id,
                    asset_id = asset_id,
                    operation = operation,
                    service_id = supplier,
                    price = price | {'credential': key.attribution()},
                    status = 'calling',
                    created_at = datetime.now(tz = UTC).isoformat(),
                )
            )
        result = {'usage': None, 'cost': None}
        try:
            yield result
        except asyncio.CancelledError:
            try:
                with self.database.session(write = True) as session:
                    session.execute(statement = update(MediaCall)
                        .where(MediaCall.id == call_id, MediaCall.status == 'calling')
                        .values(status = 'uncertain'))
            except Exception:
                logger.exception('取消媒体调用后未能更新调用账本 %s', call_id)
            raise
        except PROVIDER_ERRORS as error:
            with self.database.session(write = True) as session:
                call = session.get(entity = MediaCall, ident = call_id)
                call.status = 'uncertain' if isinstance(error, httpx.TransportError) else 'failed'
                call.error = error.reason if isinstance(error, CredentialFailure) else type(error).__name__
            raise
        else:
            with self.database.session(write = True) as session:
                call = session.get(entity = MediaCall, ident = call_id)
                call.status = 'completed'
                call.usage = result['usage']
                call.estimated_cost = str(result['cost']) if result['cost'] is not None else None

    def _changed(self, *, session, asset_id: str, index: bool) -> None:
        rows = list(
            session.scalars(
                statement = select(Message)
                .join(MessageAsset, MessageAsset.message_id == Message.id)
                .where(MessageAsset.asset_id == asset_id)
            )
        )
        kinds = dict(session.execute(statement = select(Conversation.id, Conversation.kind).where(
            Conversation.id.in_({row.conversation_id for row in rows}),
        )).all())
        personal = [row for row in rows if kinds[row.conversation_id] in (ConversationKind.PRIVATE, ConversationKind.GROUP)]
        stickers = [
            row for row in rows
            if row.kind == 'sticker' and kinds[row.conversation_id] in (ConversationKind.HUMAN, ConversationKind.SHARED)
        ]
        if index:
            earliest = {}
            for row in rows:
                if kinds[row.conversation_id] == ConversationKind.HUMAN:
                    continue
                earliest[row.conversation_id] = min(
                    earliest.get(row.conversation_id, row.seq), row.seq
                )
            for conversation, sequence in earliest.items():
                dirty = session.get(entity = IndexDirty, ident = conversation)
                if dirty is None:
                    session.add(
                        instance = IndexDirty(conversation_id = conversation, from_seq = sequence)
                    )
                else:
                    dirty.from_seq = min(dirty.from_seq, sequence)
        for row in personal + stickers:
            for account_id in message_delivery(session = session, message = row):
                emit(
                    session = session, account_id = account_id, kind = 'message.upsert',
                    entity_id = row.id, payload = {},
                )

    def note(
        self,
        *,
        asset_id: str,
        source: str,
        status: str,
        text: str = '',
        preserve_ready: bool = False,
    ) -> None:
        with self.database.session(write = True) as session:
            check_reply_scope(session = session)
            existing = session.get(entity = MediaNote, ident = (asset_id, source))
            if existing is not None and (
                (preserve_ready and existing.status == 'ready') or (existing.status, existing.text) == (status, text)
            ):
                return
            session.merge(
                instance = MediaNote(
                    asset_id = asset_id,
                    source = source,
                    status = status,
                    text = text,
                    updated_at = time.time(),
                )
            )
            if source.startswith('stt:'):
                asset = session.get(entity = Asset, ident = asset_id)
                if asset.transcript_source is None and status == 'ready' and text:
                    asset.transcript_source = source
                if asset.transcript_source not in (None, source):
                    return
            session.flush()
            self._changed(
                session = session, asset_id = asset_id, index = status == 'ready' and bool(text)
            )

    def _finish_abandoned_transcript(self, *, asset_id: str, source: str) -> None:
        """持有本次转写的锁时，只提交已登记处理的终止状态。"""
        with self.database.session(write = True) as session:
            note = session.get(entity = MediaNote, ident = (asset_id, source))
            if note is None or note.status != 'processing':
                return
            note.status = 'failed'
            asset = session.get(entity = Asset, ident = asset_id)
            if asset.transcript_source in (None, source):
                self._changed(session = session, asset_id = asset_id, index = False)

    async def transcript(
        self, *, task_id: str, account_id: str, asset: dict, service_id: str, requested: bool
    ) -> str:
        source = 'stt:' + service_id
        async with self.locks[hash((asset['id'], service_id)) % len(self.locks)]:
            with self.database.session() as session:
                prior = session.get(entity = MediaNote, ident = (asset['id'], source))
                if prior is not None and prior.status == 'ready':
                    return '[语音转写] ' + prior.text if prior.text else '[语音：未识别到文字]'
                if not requested:
                    return (
                        '[语音：识别失败]'
                        if prior is not None and prior.status == 'failed'
                        else '[语音]'
                    )
            service = self.stt.get(service_id)
            if service is None:
                return '[语音：识别服务不可用]'
            key = self.credentials.bind(account_id = account_id, group = service.api_key_env)
            self.note(asset_id = asset['id'], source = source, status = 'processing')
            try:
                try:
                    async with self.usage(
                        account_id = account_id,
                        task_id = task_id,
                        asset_id = asset['id'],
                        operation = 'stt',
                        supplier = service.id,
                        key = key,
                        price = {
                            'version': service.price_version,
                            'currency': service.currency,
                            'per_hour': str(service.per_hour),
                        },
                    ) as call:
                        value = await self.gateway.transcribe(
                            service = service, path = self.assets.path(asset_id = asset['id']), key = key,
                        )
                        duration = value.get('duration_ms', asset['duration_ms'])
                        call['usage'] = {'duration_ms': duration, 'request_id': value.get('request_id')}
                        call['cost'] = (
                            Decimal(max(1, math.ceil(duration / 1000))) / 3600 * service.per_hour
                        )
                    transcript = value['text'].strip()
                    self.note(asset_id = asset['id'], source = source, status = 'ready', text = transcript)
                    return '[语音转写] ' + transcript if transcript else '[语音：未识别到文字]'
                except PROVIDER_ERRORS as error:
                    self.note(asset_id = asset['id'], source = source, status = 'failed')
                    if isinstance(error, CredentialFailure):
                        raise
                    return '[语音：识别失败]'
            except (ReplyScopeChanged, asyncio.CancelledError):
                try:
                    self._finish_abandoned_transcript(asset_id = asset['id'], source = source)
                except Exception:
                    logger.exception('转写中断后未能更新附件状态 %s', asset['id'])
                raise

    async def release(self, *, model: ModelService, file_id: str, key: BoundKey) -> None:
        try:
            await self.gateway.release_document(model = model, file_id = file_id, key = key)
        except PROVIDER_ERRORS:
            logger.warning('供应商文件回收未完成 %s', file_id)

    def _finish_abandoned_document(self, *, asset_id: str, source: str) -> None:
        """在同来源的上传锁内结束本次处理，并同步实际展示的状态。"""
        with self.database.session(write = True) as session:
            note = session.get(entity = MediaNote, ident = (asset_id, source))
            if note is None or note.status != 'processing':
                return
            message_id = session.scalar(statement = select(MessageAsset.message_id)
                .where(MessageAsset.asset_id == asset_id).limit(1))
            visible = message_id is not None and attached(
                session = session, message_ids = [message_id],
            )[message_id].get('media_source') == source
            note.status = 'failed'
            if visible:
                self._changed(session = session, asset_id = asset_id, index = False)

    async def document(
        self,
        *,
        task_id: str,
        account_id: str,
        asset: dict,
        model: ModelService,
        stack: AsyncExitStack,
    ) -> list[dict]:
        """同来源串行提交解析状态，文件引用的后续使用由准备回合管理。"""
        purpose = (
            'user_data'
            if Path(asset['name']).suffix.casefold() in PLAIN_FORMATS
            else 'text_recognition'
        )
        price = self.options.document_price_per_page
        source = 'files:' + model.id
        asset_id = asset['id']

        def record(status: str) -> None:
            self.note(asset_id = asset_id, source = source, status = status, preserve_ready = True)

        lock = self._document_locks.setdefault((asset_id, source), asyncio.Lock())
        async with lock:
            key = self.credentials.bind(account_id = account_id, group = model.api_key_env)
            record('processing')
            try:
                try:
                    async with self.usage(
                        account_id = account_id,
                        task_id = task_id,
                        asset_id = asset_id,
                        operation = 'file',
                        supplier = model.id,
                        key = key,
                        price = {
                            'currency': model.price.currency,
                            'version': model.price.version,
                            'per_page': None if price is None else str(price),
                        },
                    ) as call:
                        data = await self.gateway.upload_document(
                            model = model,
                            path = self.assets.path(asset_id = asset_id),
                            name = asset['name'],
                            mime = asset['mime'],
                            purpose = purpose,
                            key = key,
                        )
                        stack.push_async_callback(self.release, model = model, file_id = data['id'], key = key)
                        pages = data.get('page_count')
                        call['usage'] = {
                            'bytes': asset['size'],
                            'pages': pages,
                            'purpose': purpose,
                            'file_id': data['id'],
                        }
                        call['cost'] = (
                            Decimal(0)
                            if purpose == 'user_data'
                            else price * pages
                            if price is not None and isinstance(pages, int)
                            else None
                        )
                    record('ready')
                    return [{'type': 'file', 'file_id': data['id']}]
                except PROVIDER_ERRORS as error:
                    record('failed')
                    if isinstance(error, CredentialFailure):
                        raise
                    return [text_block(f'[文件：{asset["name"]}，解析失败]')]
            except (ReplyScopeChanged, asyncio.CancelledError):
                try:
                    self._finish_abandoned_document(asset_id = asset_id, source = source)
                except Exception:
                    logger.exception('文件解析中断后未能更新附件状态 %s', asset_id)
                raise

    @asynccontextmanager
    async def history(
        self,
        *,
        task_id: str,
        account_id: str,
        context: dict,
        model: ModelService,
        preparing: bool,
        previous: dict | None = None,
    ):
        role = context['snapshot']['role']
        blocks = {}
        transcripts = previous.copy() if previous else {}
        image_count = file_count = 0
        inputs = set(context['input_ids'])
        readable = inputs | {
            message['reference_id'] for message in context['messages'] if message['id'] in inputs
        }
        async with AsyncExitStack() as stack:
            for message in reversed(context['messages']):
                asset = message['asset']
                if asset is None:
                    continue
                kind = asset['kind']
                if kind == 'image':
                    extra = [text_block('[图片]')]
                    if (
                        'vision' in model.capabilities
                        and image_count < self.options.images_per_round
                    ):
                        image_count += 1
                        try:
                            image = await asyncio.to_thread(
                                frames,
                                path = self.assets.path(asset_id = asset['id']),
                                maximum = 1,
                            )
                            extra = [text_block('[图片]'), *image]
                        except (OSError, ValueError):
                            extra = [text_block('[图片：读取失败]')]
                        else:
                            if preparing and message['id'] in readable:
                                await self.describe_picture(
                                    task_id = task_id, account_id = account_id,
                                    asset_id = asset['id'], model = model, image = image,
                                )
                elif kind == 'file':
                    extra = [text_block(f'[文件：{asset["name"]}，未解析]')]
                    if (
                        preparing
                        and role.get('file_reading')
                        and 'files' in model.capabilities
                        and message['id'] in readable
                        and file_count < self.options.files_per_round
                    ):
                        file_count += 1
                        extra = await self.document(
                            task_id = task_id,
                            account_id = account_id,
                            asset = asset,
                            model = model,
                            stack = stack,
                        )
                        if extra[0]['type'] == 'file':
                            extra.insert(0, text_block(f'[文件：{asset["name"]}]'))
                elif kind == 'voice':
                    value = '[语音]'
                    if message['sender_kind'] == 'user' and role.get('stt_service'):
                        value = transcripts.get(asset['id'])
                        if value is None:
                            value = await self.transcript(
                                task_id = task_id,
                                account_id = account_id,
                                asset = asset,
                                service_id = role['stt_service'],
                                requested = message['id'] in readable,
                            )
                            if value != '[语音]':
                                transcripts[asset['id']] = value
                    extra = [text_block(value)]
                else:
                    detail = ' '.join(
                        part for part in (asset['description'], '、'.join(asset['tags'])) if part
                    )
                    extra = [text_block(f'[表情：{detail}]' if detail else '[表情]')]
                blocks[message['id']] = extra
            yield blocks, transcripts

    async def describe_picture(
        self, *, task_id: str, account_id: str, asset_id: str, model: ModelService, image: list[dict],
    ) -> None:
        """共享派生描述只依据图片，角色的上下文留在回合内。"""
        source = 'image-only:' + model.id
        async with self.locks[hash((asset_id, source)) % len(self.locks)]:
            with self.database.session() as session:
                if session.get(entity = MediaNote, ident = (asset_id, source)) is not None:
                    return
            try:
                result = await self.completions.complete(
                    task_id = task_id, account_id = account_id, model = model, stage = 'image_note',
                    messages = [{
                        'role': 'user',
                        'content': [text_block('简短描述画面可见的内容，直接输出描述。'), *image],
                    }],
                )
            except (ModelFailure, CredentialFailure):
                return
            description = (result.get('content') or '').strip()[:320]
            if description:
                self.note(asset_id = asset_id, source = source, status = 'ready', text = description)

    def candidates(self, *, account_id: str, query: str) -> list[dict]:
        stickers = [
            item
            for item in self.assets.stickers(account_id = account_id)
            if item['description'] or item['tags']
        ]
        if not stickers:
            return []
        query_terms = set(terms(query))
        rated = sorted(
            stickers,
            key = lambda item: len(
                query_terms.intersection(terms(' '.join([item['description'], *item['tags']])))
            ),
            reverse = True,
        )
        return [
            {key: item[key] for key in ('id', 'name', 'description', 'tags')} for item in rated[:12]
        ]

    async def voice(self, *, task_id: str, account_id: str, role: dict, text: str) -> dict | None:
        service = self.tts.get(role.get('tts_service'))
        voice = role.get('tts_voice')
        if service is None or voice not in service.voices:
            return None
        key = self.credentials.bind(account_id = account_id, group = service.api_key_env)
        try:
            async with self.usage(
                account_id = account_id,
                task_id = task_id,
                asset_id = None,
                operation = 'tts',
                supplier = service.id,
                key = key,
                price = {
                    'version': service.price_version,
                    'currency': service.currency,
                    'per_million_characters': str(service.per_million_characters),
                },
            ) as call:
                audio = await self.gateway.synthesize(
                    service = service, voice = voice, text = text, limit = self.options.voice_bytes,
                    key = key,
                )
                characters = len(text) + (
                    len(HAN.findall(text)) if service.protocol == 'deepseek' else 0
                )
                call['usage'] = {'characters': characters, 'voice': voice, 'bytes': len(audio)}
                call['cost'] = Decimal(characters) / 1000000 * service.per_million_characters
            return await asyncio.to_thread(
                self.assets.save,
                stream = BytesIO(audio),
                asset_id = str(uuid4()),
                account_id = account_id,
                kind = 'voice',
                name = '语音.wav',
            )
        except CredentialFailure:
            raise
        except (*PROVIDER_ERRORS, AccountError):
            return None

    def recover(self) -> None:
        """启动时标记上一进程中断的媒体处理。"""
        with self.database.session(write = True) as session:
            session.execute(
                statement = update(MediaCall)
                .where(MediaCall.status == 'calling')
                .values(status = 'uncertain')
            )
            pending = list(session.scalars(
                statement = select(MediaNote).where(MediaNote.status == 'processing')
            ))
            for note in pending:
                note.status = 'failed'
                note.updated_at = time.time()
            session.flush()
            for asset_id in {note.asset_id for note in pending}:
                self._changed(session = session, asset_id = asset_id, index = False)

    async def serve(self, *, model: ModelService) -> None:
        """轮询已经启用的表情标注工作。"""
        candidates = select(Asset).where(Asset.kind == 'sticker', Asset.status.in_(('pending', 'unavailable')))
        if self.public_sticker_account is None:
            candidates = candidates.where(Asset.owner_id.is_not(None))
        while True:
            with self.database.session() as session:
                asset = session.scalar(
                    statement = candidates.order_by(Asset.created_at).limit(1)
                )
            if asset is None:
                await asyncio.sleep(delay = 1)
                continue
            await self.label(asset = asset, model = model)

    async def label(self, *, asset: Asset, model: ModelService) -> None:
        try:
            images = await asyncio.to_thread(
                frames,
                path = self.assets.path(asset_id = asset.id),
                maximum = self.options.sticker_frames,
            )
            response = await self.completions.complete(
                task_id = None,
                account_id = asset.owner_id or self.public_sticker_account,
                asset_id = asset.id,
                model = model,
                stage = 'sticker_label',
                json_mode = True,
                messages = [
                    {
                        'role': 'user',
                        'content': [
                            text_block(
                                '这些是同一个表情的代表帧。简述画面和情绪，给出使用场合的标签。返回 JSON：'
                                '{"description":"生动简短的画面描述","tags":["标签"]}。',
                            ),
                            *images,
                        ],
                    }
                ],
            )
            value = json.loads(s = response['content'])
            description = value['description'].strip()[:320]
            tags = list(
                dict.fromkeys(
                    tag.strip()[:32]
                    for tag in value['tags']
                    if isinstance(tag, str) and tag.strip()
                )
            )[:12]
            status = 'ready' if description or tags else 'failed'
        except (ModelFailure, CredentialFailure, OSError, ValueError, KeyError, TypeError, AttributeError):
            description, tags, status = '', [], 'failed'
        with self.database.session(write = True) as session:
            stored = session.get(entity = Asset, ident = asset.id)
            stored.description, stored.tags, stored.status = description, tags, status
            sticker_event(session = session, asset = stored)
            self._changed(session = session, asset_id = asset.id, index = status == 'ready')
