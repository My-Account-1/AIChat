"""受账号归属约束的附件字节与素材目录。"""

import asyncio
import hashlib
import logging
import mimetypes
import re
import wave
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import BinaryIO
from uuid import NAMESPACE_URL, uuid4, uuid5

from PIL import Image, UnidentifiedImageError
from sqlalchemy import func, or_, select
from sqlalchemy.orm import Session

from aichat.config import PARSED_FORMATS, PLAIN_FORMATS, MediaOptions
from aichat.modules.accounts import AccountError
from aichat.modules.chat.access import visible_records
from aichat.modules.sync import emit
from aichat.storage.database import Database
from aichat.storage.media import Asset, MediaCall, MediaNote, MessageAsset
from aichat.storage.moments import MomentRecord
from aichat.storage.tables import Conversation, Message

IMAGE_TYPES = {'JPEG': 'image/jpeg', 'PNG': 'image/png', 'WEBP': 'image/webp', 'GIF': 'image/gif'}
logger = logging.getLogger(__name__)


def asset_payload(asset: Asset) -> dict:
    return {
        key: getattr(asset, key)
        for key in (
            'id',
            'kind',
            'name',
            'mime',
            'size',
            'duration_ms',
            'animated',
            'description',
            'tags',
            'status',
        )
    } | {'public': asset.owner_id is None}


def resolve_asset(*, session: Session, account_id: str, asset_id: str) -> Asset:
    asset = session.get(entity = Asset, ident = asset_id)
    if asset is None or asset.owner_id not in (account_id, None):
        raise AccountError(message = '附件不存在', status = 404)
    return asset


def attached(*, session: Session, message_ids: list[str], include_notes: bool = True) -> dict[str, dict]:
    """消息只引用一个附件，转写及描述以派生状态随原消息读出。"""
    if not message_ids:
        return {}
    rows = session.execute(
        statement = select(MessageAsset.message_id, Asset)
        .join(Asset, Asset.id == MessageAsset.asset_id)
        .where(MessageAsset.message_id.in_(message_ids))
    ).all()
    if not rows:
        return {}
    if not include_notes:
        return {message_id: asset_payload(asset) for message_id, asset in rows}
    preferred = {asset.id: asset.transcript_source for _, asset in rows}
    notes = {}
    for note in session.scalars(
        statement = select(MediaNote)
        .where(MediaNote.asset_id.in_({asset.id for _, asset in rows}))
        .order_by(MediaNote.updated_at.desc())
    ):
        source = preferred[note.asset_id]
        if source is not None and note.source != source:
            continue
        if note.asset_id not in notes or (
            note.status == 'ready' and notes[note.asset_id].status != 'ready'
        ):
            notes[note.asset_id] = note
    return {
        message_id: asset_payload(asset)
        | (
            {
                'processing': notes[asset.id].status,
                'media_text': notes[asset.id].text,
                'media_source': notes[asset.id].source,
            }
            if asset.id in notes
            else {}
        )
        for message_id, asset in rows
    }


def memory_body(*, text: str, asset: dict | None) -> str:
    """索引包含可读媒体文字，文件始终以文件名和原始随附正文检索。"""
    if asset is None:
        return text
    kind = asset['kind']
    if kind == 'file':
        content = f'[文件：{asset["name"]}]'
    elif kind == 'sticker':
        content = '[表情] ' + ' '.join([asset['description'], *asset['tags']]).strip()
    else:
        content = ('[图片]' if kind == 'image' else '[语音]') + ' ' + asset.get('media_text', '')
    return '\n'.join(part.strip() for part in (text, content) if part.strip())


def sticker_event(*, session: Session, asset: Asset) -> None:
    if asset.owner_id is not None:
        emit(
            session = session,
            account_id = asset.owner_id,
            kind = 'sticker.upsert',
            entity_id = asset.id,
            payload = asset_payload(asset),
        )


def inspect_file(*, path: Path, kind: str, name: str, seconds: int) -> tuple[str, int | None, bool]:
    """以字节验证可解码图片及录音，文件名承担下载和格式选择。"""
    if kind in ('image', 'sticker'):
        try:
            with Image.open(fp = path) as img:
                if img.format not in IMAGE_TYPES or img.width * img.height > 24_000_000:
                    raise ValueError('unsupported image')
                mime = IMAGE_TYPES[img.format]
                animated = img.is_animated if hasattr(img, 'is_animated') else False
                img.load()
                return mime, None, animated
        except (UnidentifiedImageError, Image.DecompressionBombError, OSError, ValueError) as error:
            raise AccountError(message = '请选择可读取的 JPEG、PNG、WebP 或 GIF 图片') from error
    if kind == 'voice':
        try:
            with wave.open(f = str(path), mode = 'rb') as audio:
                hz = audio.getframerate()
                frames = audio.getnframes()
                if (
                    audio.getsampwidth() != 2
                    or audio.getnchannels() not in (1, 2)
                    or hz not in (8000, 16000, 22050, 24000, 32000, 44100, 48000)
                    or not 0 < frames <= seconds * hz
                    or len(audio.readframes(frames)) != frames * audio.getnchannels() * 2
                ):
                    raise ValueError('unsupported recording')
                return 'audio/wav', round(frames * 1000 / hz), False
        except (wave.Error, EOFError, ValueError) as error:
            raise AccountError(message = f'录音需为不超过 {seconds} 秒的 PCM WAV') from error
    extension = Path(name).suffix.casefold()
    if extension not in PARSED_FORMATS | PLAIN_FORMATS:
        raise AccountError(message = '暂不支持这种文件格式')
    mime = mimetypes.guess_file_type(path = name)[0] or 'application/octet-stream'
    return mime, None, False


class Assets:
    """上传完成后才发布素材记录，下载和模型选用服从同一账号范围。"""

    def __init__(self, *, database: Database, options: MediaOptions, annotate: bool):
        self.database = database
        self.directory = database.path.parent / 'assets'
        self.directory.mkdir(exist_ok = True)
        self.options = options
        self.annotate = annotate

    def path(self, *, asset_id: str) -> Path:
        return self.directory / asset_id

    def limit(self, *, kind: str) -> int:
        return {'file': self.options.file_bytes, 'voice': self.options.voice_bytes}.get(
            kind, self.options.image_bytes
        )

    def save(
        self,
        *,
        stream: BinaryIO,
        asset_id: str,
        account_id: str | None,
        kind: str,
        name: str,
        description: str = '',
        tags: list[str] | None = None,
    ) -> dict:
        name = re.sub(
            pattern = r'[\x00-\x1f\x7f]', repl = '', string = name.replace('\\', '/').rsplit('/', 1)[-1]
        ).strip()
        if not name or len(name) > 240:
            raise AccountError(message = '文件名需在 1 至 240 字符之间')
        limit = self.limit(kind = kind)
        temp = self.directory / f'.{uuid4()}.part'
        digest = hashlib.sha256()
        size = 0
        try:
            with temp.open(mode = 'wb') as output:
                while chunk := stream.read(1024 * 256):
                    size += len(chunk)
                    if size > limit:
                        raise AccountError(message = '附件超过服务器大小限制', status = 413)
                    digest.update(chunk)
                    output.write(chunk)
            if not size:
                raise AccountError(message = '附件为空')
            mime, duration, animated = inspect_file(
                path = temp, kind = kind, name = name, seconds = self.options.voice_seconds
            )
            with self.database.session(write = True) as session:
                existing = session.get(entity = Asset, ident = asset_id)
                if existing is not None:
                    if (existing.owner_id, existing.digest, existing.kind, existing.name) != (
                        account_id,
                        digest.hexdigest(),
                        kind,
                        name,
                    ):
                        raise AccountError(message = '附件重试内容不一致', status = 409)
                    return asset_payload(existing)
                asset = Asset(
                    id = asset_id,
                    owner_id = account_id,
                    kind = kind,
                    name = name,
                    mime = mime,
                    size = size,
                    digest = digest.hexdigest(),
                    duration_ms = duration,
                    animated = animated,
                    description = description,
                    tags = tags or [],
                    status = (
                        ('pending' if self.annotate else 'unavailable')
                        if kind == 'sticker' and not (description or tags)
                        else 'ready'
                    ),
                    created_at = datetime.now(tz = UTC).isoformat(),
                )
                session.add(instance = asset)
                session.flush()
                temp.replace(target = self.path(asset_id = asset_id))
                if kind == 'sticker':
                    sticker_event(session = session, asset = asset)
                return asset_payload(asset)
        finally:
            temp.unlink(missing_ok = True)

    def get(self, *, account_id: str, asset_id: str) -> Asset:
        with self.database.session() as session:
            asset = session.get(entity = Asset, ident = asset_id)
            if asset is not None:
                if asset.owner_id in (account_id, None):
                    return asset
                shared = session.scalar(statement = select(MessageAsset.message_id)
                    .join(Message, Message.id == MessageAsset.message_id)
                    .join(Conversation, Conversation.id == Message.conversation_id)
                    .where(
                        MessageAsset.asset_id == asset_id,
                        visible_records(account_id = account_id, message_seq = Message.seq),
                    ).limit(1))
                if shared is not None:
                    return asset
            raise AccountError(message = '附件不存在', status = 404)

    def _unpublished(self):
        images = func.json_each(MomentRecord.images).table_valued('value', joins_implicitly = True)
        return select(Asset).where(
            Asset.owner_id.is_not(None),
            Asset.kind != 'sticker',
            ~select(MessageAsset.message_id).where(MessageAsset.asset_id == Asset.id).exists(),
            ~select(MediaNote.asset_id).where(MediaNote.asset_id == Asset.id).exists(),
            ~select(MediaCall.asset_id).where(MediaCall.asset_id == Asset.id).exists(),
            ~select(MomentRecord.id).where(
                MomentRecord.account_id == Asset.owner_id,
                images.c.value == Asset.id,
            ).exists(),
        )

    def discard_unpublished(self, *, asset_id: str, before: str | None = None) -> None:
        """在写事务内核实身份与引用，避免和发布或同 ID 上传交错。"""
        with self.database.session(write = True) as session:
            query = self._unpublished().where(Asset.id == asset_id)
            if before is not None:
                query = query.where(Asset.created_at < before)
            asset = session.scalar(statement = query)
            if asset is not None:
                session.delete(instance = asset)
                session.flush()
                self.path(asset_id = asset_id).unlink(missing_ok = True)

    def prune_unpublished(self, *, now: datetime) -> None:
        """按年龄回收上传后未发布的素材，已发布记录和表情不占用此保留窗口。"""
        before = (now - timedelta(days = self.options.unpublished_retention_days)).isoformat()
        with self.database.session() as session:
            ids = list(session.scalars(statement = self._unpublished()
                .with_only_columns(Asset.id)
                .where(Asset.created_at < before)
                .order_by(Asset.created_at, Asset.id)))
        for asset_id in ids:
            try:
                self.discard_unpublished(asset_id = asset_id, before = before)
            except OSError:
                logger.exception('无法清理未发布附件 %s', asset_id)

    async def serve(self) -> None:
        """启动时及运行期间定期扫描到期的上传。"""
        while True:
            await asyncio.to_thread(self.prune_unpublished, now = datetime.now(tz = UTC))
            await asyncio.sleep(delay = 3600)

    def stickers(self, *, account_id: str) -> list[dict]:
        with self.database.session() as session:
            return [
                asset_payload(asset)
                for asset in session.scalars(
                    statement = select(Asset)
                    .where(
                        Asset.kind == 'sticker',
                        or_(Asset.owner_id == account_id, Asset.owner_id.is_(None)),
                    )
                    .order_by(Asset.created_at.desc(), Asset.id)
                )
            ]

    def import_sticker(self, *, path: Path, description: str, tags: list[str]) -> dict:
        with path.open(mode = 'rb') as stream:
            digest = hashlib.file_digest(stream, 'sha256').hexdigest()
            stream.seek(0)
            asset_id = str(
                uuid5(namespace = NAMESPACE_URL, name = 'aichat:public:' + path.name + ':' + digest)
            )
            return self.save(
                stream = stream,
                asset_id = asset_id,
                account_id = None,
                kind = 'sticker',
                name = path.name,
                description = description,
                tags = tags,
            )
