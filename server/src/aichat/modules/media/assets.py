"""受账号归属约束的附件字节与素材目录。"""

import asyncio
import hashlib
import logging
import mimetypes
import os
import re
import stat
import threading
import wave
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import BinaryIO
from uuid import NAMESPACE_URL, UUID, uuid4, uuid5

from PIL import Image, UnidentifiedImageError
from sqlalchemy import and_, case, func, or_, select
from sqlalchemy.orm import Session, aliased

from aichat.config import PARSED_FORMATS, PLAIN_FORMATS, MediaOptions
from aichat.modules.accounts import AccountError
from aichat.modules.chat.access import visible_records
from aichat.modules.media.text import render_memory_body
from aichat.modules.sync import emit
from aichat.storage.database import Database
from aichat.storage.media import Asset, MediaCall, MediaNote, MessageAsset
from aichat.storage.moments import MomentRecord
from aichat.storage.tables import Conversation, Message

IMAGE_TYPES = {'JPEG': 'image/jpeg', 'PNG': 'image/png', 'WEBP': 'image/webp', 'GIF': 'image/gif'}
logger = logging.getLogger(__name__)
_ACTIVE_PARTS_LOCK = threading.Lock()
_ACTIVE_PARTS: set[tuple[Path, str]] = set()


def assets_directory(*, database: Database) -> Path:
    """附件字节专用目录，随主库位于同一数据根下。"""
    return database.path.parent / 'assets'


def asset_path(*, database: Database, asset_id: str) -> Path:
    return assets_directory(database = database) / asset_id


def _is_regular_file(*, path: Path) -> bool:
    try:
        return stat.S_ISREG(path.lstat().st_mode)
    except OSError:
        return False


def _is_canonical_uuid(*, name: str) -> bool:
    try:
        return str(UUID(name)) == name
    except ValueError:
        return False


def _is_upload_part(*, name: str) -> bool:
    return (
        name.startswith('.')
        and name.endswith('.part')
        and _is_canonical_uuid(name = name[1:-5])
    )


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


def resolve_asset(
    *,
    session: Session,
    database: Database,
    account_id: str,
    asset_id: str,
    unavailable_code: str | None = None,
) -> Asset:
    """统一查找本人附件和公开素材，并核验磁盘字节存在。"""
    asset = session.get(entity = Asset, ident = asset_id)
    if asset is None or asset.owner_id not in (account_id, None):
        raise AccountError(message = '附件不存在', status = 404, code = unavailable_code)
    if not _is_regular_file(path = asset_path(database = database, asset_id = asset.id)):
        logger.warning('附件文件缺失 %s', asset.id)
        raise AccountError(message = '附件不存在', status = 404, code = unavailable_code)
    return asset


def _with_current_note(statement):
    """语音指定首选来源时沿用该来源，其他附件优先使用已完成的新说明。"""
    note = aliased(MediaNote)
    source = (
        select(note.source)
        .where(
            note.asset_id == Asset.id,
            or_(Asset.transcript_source.is_(None), note.source == Asset.transcript_source),
        )
        .order_by((note.status == 'ready').desc(), note.updated_at.desc(), note.source)
        .limit(1)
        .correlate(Asset)
        .scalar_subquery()
    )
    return statement.outerjoin(MediaNote, and_(MediaNote.asset_id == Asset.id, MediaNote.source == source))


def with_memory_body(statement):
    """为授权后的消息查询提供每条记录当前的可检索正文。"""
    attachments = statement.outerjoin(MessageAsset, MessageAsset.message_id == Message.id).outerjoin(
        Asset, Asset.id == MessageAsset.asset_id,
    )
    body = case(
        (Asset.id.is_(None), Message.text),
        else_ = func.render_memory_body(
            Message.text, Asset.kind, Asset.name, Asset.description, Asset.tags, MediaNote.text,
        ),
    )
    return _with_current_note(attachments), body


def attached(*, session: Session, message_ids: list[str], include_notes: bool = True) -> dict[str, dict]:
    """消息只引用一个附件，转写及描述以派生状态随原消息读出。"""
    if not message_ids:
        return {}
    statement = (
        select(MessageAsset.message_id, Asset)
        .join(Asset, Asset.id == MessageAsset.asset_id)
        .where(MessageAsset.message_id.in_(message_ids))
    )
    if not include_notes:
        return {message_id: asset_payload(asset) for message_id, asset in session.execute(statement = statement)}
    rows = session.execute(statement = _with_current_note(statement.add_columns(MediaNote)))
    return {
        message_id: asset_payload(asset)
        | (
            {
                'processing': note.status,
                'media_text': note.text,
                'media_source': note.source,
            }
            if note is not None
            else {}
        )
        for message_id, asset, note in rows
    }


def memory_body(*, text: str, asset: dict | None) -> str:
    """将当前附件资料加入原文或索引正文。"""
    if asset is None:
        return text
    return render_memory_body(
        text = text,
        kind = asset['kind'],
        name = asset['name'],
        description = asset['description'],
        tags = asset['tags'],
        media_text = asset.get('media_text'),
    )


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
        self.directory = assets_directory(database = database)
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
        temp_name = f'.{uuid4()}.part'
        temp = self.directory / temp_name
        part_key = (self.directory.resolve(), temp_name)
        digest = hashlib.sha256()
        size = 0
        with _ACTIVE_PARTS_LOCK:
            _ACTIVE_PARTS.add(part_key)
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
                    target = self.path(asset_id = existing.id)
                    try:
                        info = target.lstat()
                    except FileNotFoundError:
                        # 旧异常留下的无字节记录在全部校验匹配时原子补回字节，不重复发事件。
                        temp.replace(target = target)
                    else:
                        if not stat.S_ISREG(info.st_mode):
                            logger.warning('附件路径不是普通文件 %s', existing.id)
                            raise AccountError(message = '附件不可用', status = 409)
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
            try:
                temp.unlink(missing_ok = True)
            finally:
                with _ACTIVE_PARTS_LOCK:
                    _ACTIVE_PARTS.discard(part_key)

    def get(self, *, account_id: str, asset_id: str) -> Asset:
        with self.database.session() as session:
            asset = session.get(entity = Asset, ident = asset_id)
            permitted = False
            if asset is not None:
                if asset.owner_id in (account_id, None):
                    permitted = True
                else:
                    shared = session.scalar(statement = select(MessageAsset.message_id)
                        .join(Message, Message.id == MessageAsset.message_id)
                        .join(Conversation, Conversation.id == Message.conversation_id)
                        .where(
                            MessageAsset.asset_id == asset_id,
                            visible_records(account_id = account_id, message_seq = Message.seq),
                        ).limit(1))
                    permitted = shared is not None
        if not permitted:
            raise AccountError(message = '附件不存在', status = 404)
        if not _is_regular_file(path = self.path(asset_id = asset.id)):
            logger.warning('附件文件缺失 %s', asset.id)
            raise AccountError(message = '附件不存在', status = 404)
        return asset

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
        """先提交删除未引用记录，再在独立写锁下核实同 ID 无新记录后删除字节。"""
        deleted = False
        with self.database.session(write = True) as session:
            query = self._unpublished().where(Asset.id == asset_id)
            if before is not None:
                query = query.where(Asset.created_at < before)
            asset = session.scalar(statement = query)
            if asset is not None:
                session.delete(instance = asset)
                deleted = True
        if not deleted:
            return
        path = self.path(asset_id = asset_id)
        with self.database.session(write = True) as session:
            if session.get(entity = Asset, ident = asset_id) is not None:
                return
            try:
                info = path.lstat()
            except FileNotFoundError:
                return
            if not stat.S_ISREG(info.st_mode):
                logger.warning('未发布附件路径不是普通文件，跳过删除 %s', asset_id)
                return
            path.unlink(missing_ok = True)

    def _prune_orphan_files(self, *, cutoff_ts: float) -> None:
        """只扫描专用附件目录直层，回收超龄且无库记录的孤儿 UUID 普通文件。"""
        candidates: list[str] = []
        try:
            with os.scandir(path = self.directory) as entries:
                for entry in entries:
                    if not _is_canonical_uuid(name = entry.name):
                        continue
                    try:
                        info = entry.stat(follow_symlinks = False)
                    except FileNotFoundError:
                        continue
                    except OSError:
                        logger.exception('无法读取附件文件状态 %s', entry.name)
                        continue
                    if stat.S_ISREG(info.st_mode) and info.st_mtime < cutoff_ts:
                        candidates.append(entry.name)
        except OSError:
            logger.exception('无法扫描附件目录 %s', self.directory)
            return
        if not candidates:
            return
        candidates.sort()
        existing: set[str] = set()
        with self.database.session() as session:
            for start in range(0, len(candidates), 500):
                batch = candidates[start : start + 500]
                existing.update(
                    session.scalars(statement = select(Asset.id).where(Asset.id.in_(batch)))
                )
        for asset_id in candidates:
            if asset_id in existing:
                continue
            try:
                self._discard_orphan_file(asset_id = asset_id, cutoff_ts = cutoff_ts)
            except OSError:
                logger.exception('无法清理孤儿附件文件 %s', asset_id)

    def _discard_orphan_file(self, *, asset_id: str, cutoff_ts: float) -> None:
        """在写锁内复核无记录且仍为超龄普通文件后再删除。"""
        path = self.path(asset_id = asset_id)
        with self.database.session(write = True) as session:
            if session.get(entity = Asset, ident = asset_id) is not None:
                return
            try:
                info = path.lstat()
            except FileNotFoundError:
                return
            if not stat.S_ISREG(info.st_mode) or info.st_mtime >= cutoff_ts:
                return
            path.unlink(missing_ok = True)

    def _prune_stale_parts(self, *, cutoff_ts: float) -> None:
        """只扫描专用附件目录直层，回收超龄且非本进程在途写入的上传临时文件。"""
        directory_key = self.directory.resolve()
        candidates: list[tuple[str, int, int, int, int]] = []
        try:
            with os.scandir(path = self.directory) as entries:
                for entry in entries:
                    if not _is_upload_part(name = entry.name):
                        continue
                    try:
                        info = (self.directory / entry.name).lstat()
                    except FileNotFoundError:
                        continue
                    except OSError:
                        logger.exception('无法读取上传临时文件状态 %s', entry.name)
                        continue
                    if (
                        stat.S_ISREG(info.st_mode)
                        and info.st_mtime < cutoff_ts
                        and info.st_dev != 0
                        and info.st_ino != 0
                    ):
                        candidates.append((entry.name, info.st_dev, info.st_ino, info.st_mtime_ns, info.st_size))
        except OSError:
            logger.exception('无法扫描附件目录 %s', self.directory)
            return
        if not candidates:
            return
        candidates.sort(key = lambda item: item[0])
        for name, device, inode, mtime_ns, size in candidates:
            try:
                self._discard_stale_part(
                    directory_key = directory_key,
                    name = name,
                    device = device,
                    inode = inode,
                    mtime_ns = mtime_ns,
                    size = size,
                    cutoff_ts = cutoff_ts,
                )
            except OSError:
                logger.exception('无法清理上传临时文件 %s', name)

    def _discard_stale_part(
        self,
        *,
        directory_key: Path,
        name: str,
        device: int,
        inode: int,
        mtime_ns: int,
        size: int,
        cutoff_ts: float,
    ) -> None:
        """在活跃写入锁内复核普通文件身份、年龄与字节未变化后再删除。"""
        path = self.directory / name
        with _ACTIVE_PARTS_LOCK:
            if (directory_key, name) in _ACTIVE_PARTS:
                return
            try:
                info = path.lstat()
            except FileNotFoundError:
                return
            if (
                not stat.S_ISREG(info.st_mode)
                or info.st_mtime >= cutoff_ts
                or info.st_dev == 0
                or info.st_ino == 0
                or (info.st_dev, info.st_ino) != (device, inode)
                or info.st_mtime_ns != mtime_ns
                or info.st_size != size
            ):
                return
            path.unlink(missing_ok = True)

    def prune_unpublished(self, *, now: datetime) -> None:
        """按年龄回收上传后未发布的素材、遗留孤儿文件与过期上传临时文件，已发布记录和表情不占用此保留窗口。"""
        cutoff = now - timedelta(days = self.options.unpublished_retention_days)
        before = cutoff.isoformat()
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
        cutoff_ts = cutoff.timestamp()
        self._prune_orphan_files(cutoff_ts = cutoff_ts)
        self._prune_stale_parts(cutoff_ts = cutoff_ts)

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
