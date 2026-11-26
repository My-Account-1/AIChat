"""异步维护私聊与群聊的分词和向量索引。"""

import asyncio
import json
import time
from datetime import datetime

from sqlalchemy import case, delete, func, or_, select, text, update
from sqlalchemy.orm import Session, aliased

from aichat.adapters.dashscope import DashScope
from aichat.config import MemoryOptions
from aichat.modules.media.assets import attached, memory_body
from aichat.modules.memory.encoding import SHARED_INDEX, IndexEncoding
from aichat.modules.memory.text import (
    Segment,
    group_segments,
    normalize,
    split_message,
    terms,
    units,
)
from aichat.storage.database import Database
from aichat.storage.groups import GroupBoundary, GroupMember
from aichat.storage.media import IndexDirty
from aichat.storage.memory import ChunkSource, IndexProgress, IndexVersion, MemoryText, SearchChunk
from aichat.storage.moments import MomentIndex
from aichat.storage.tables import Conversation, ConversationKind, Message, Role


_SIGNATURE_VERSION = 'conversation-v1'


def _signature_parts(signature: str) -> tuple[list[int], list[str | int] | None] | None:
    """解出当前索引和开发候选 v5 共有的切分与编码配置。"""
    try:
        value = json.loads(s = signature)
    except (ValueError, RecursionError):
        return None
    if not isinstance(value, list):
        return None
    if len(value) == 3 and value[0] == _SIGNATURE_VERSION:
        _, lexical, embedding = value
    elif len(value) == 5 and value[0] == 'conversation-v5':
        lexical, embedding = value[1:4], value[4]
    else:
        return None
    if not isinstance(lexical, list) or len(lexical) != 3 or any(type(part) is not int for part in lexical):
        return None
    if embedding is not None and (
        not isinstance(embedding, list) or len(embedding) != 3
        or not isinstance(embedding[0], str) or not isinstance(embedding[1], str)
        or type(embedding[2]) is not int or embedding[2] < 1
    ):
        return None
    return lexical, embedding


class MemoryIndex:
    """按会话消费正式消息，全文和向量各自就绪。"""

    def __init__(self, *, database: Database, options: MemoryOptions, semantic: DashScope | None):
        self.database = database
        self.options = options
        self.semantic = semantic
        self.encoding = IndexEncoding(retry_seconds = options.retry_seconds)

    def initialize(self, *, rebuild: bool = False) -> None:
        """切分变化时重建聊天索引，编码配置变化时失效聊天与朋友圈旧向量并保留词法索引。"""
        semantic = self.options.semantic
        lexical = [self.options.chunk_tokens, self.options.overlap_messages, self.options.gap_seconds]
        embedding = semantic.embedding_signature if semantic else None
        signature = json.dumps(obj = [_SIGNATURE_VERSION, lexical, embedding])
        with self.database.session(write = True) as session:
            current = session.get(entity = IndexVersion, ident = 1)
            if not rebuild and current and current.signature == signature:
                return
            previous = _signature_parts(current.signature) if current and not rebuild else None
            chat_rebuilt = previous is None or previous[0] != lexical
            embedding_changed = previous is None or previous[1] != embedding
            if chat_rebuilt:
                session.execute(statement = text('DELETE FROM memory_fts'))
                for table in (SearchChunk, MemoryText, IndexProgress, IndexDirty):
                    session.execute(statement = delete(table))
            elif embedding_changed:
                session.execute(
                    statement = update(SearchChunk)
                    .where(or_(SearchChunk.vector.is_not(None), SearchChunk.vector_space.is_not(None)))
                    .values(vector = None, vector_space = None)
                )
            if embedding_changed:
                session.execute(
                    statement = update(MomentIndex)
                    .where(or_(MomentIndex.vector.is_not(None), MomentIndex.vector_space.is_not(None)))
                    .values(vector = None, vector_space = None)
                )
            session.merge(instance = IndexVersion(id = 1, signature = signature))

    def _reset_dirty(self) -> None:
        """从包含派生文本变化的第一片段续建，保留前面的向量。"""
        with self.database.session() as session:
            if session.scalar(statement = select(IndexDirty.conversation_id).limit(1)) is None:
                return
        with self.database.session(write = True) as session:
            for dirty in list(session.scalars(statement = select(IndexDirty))):
                progress = session.get(entity = IndexProgress, ident = dirty.conversation_id)
                if progress is not None and progress.last_seq >= dirty.from_seq:
                    position = session.scalar(statement = select(func.min(SearchChunk.ordinal)).where(
                        SearchChunk.conversation_id == dirty.conversation_id,
                        SearchChunk.last_seq >= dirty.from_seq,
                    ))
                    if position is not None:
                        cutoff = session.scalar(statement = select(func.coalesce(func.max(SearchChunk.last_seq), 0)).where(
                            SearchChunk.conversation_id == dirty.conversation_id,
                            SearchChunk.ordinal < position,
                        ))
                        session.execute(
                            statement = text('DELETE FROM memory_fts WHERE rowid IN (SELECT id FROM search_chunks WHERE conversation_id = :conversation AND ordinal >= :position)'),
                            params = {'conversation': dirty.conversation_id, 'position': position},
                        )
                        session.execute(statement = delete(SearchChunk).where(
                            SearchChunk.conversation_id == dirty.conversation_id, SearchChunk.ordinal >= position,
                        ))
                        session.execute(statement = delete(MemoryText).where(MemoryText.message_id.in_(
                            select(Message.id).where(Message.conversation_id == dirty.conversation_id, Message.seq > cutoff)
                        )))
                        progress.last_seq = cutoff
                session.delete(instance = dirty)

    def _pending(self, *, immediate: bool):
        with self.database.session() as session:
            elapsed = 0 if immediate else self.options.settle_seconds
            last_seq = func.coalesce(IndexProgress.last_seq, 0)
            due = (
                select(Message.seq)
                .where(
                    Message.conversation_id == Conversation.id,
                    Message.seq > last_seq,
                    Message.received_at <= time.time() - elapsed,
                    self._eligible(Message.seq),
                )
                .correlate(Conversation, IndexProgress, Role)
                .exists()
            )
            return session.execute(
                statement = select(Conversation.id, last_seq)
                .outerjoin(Role, Role.id == Conversation.role_id)
                .outerjoin(IndexProgress, IndexProgress.conversation_id == Conversation.id)
                .where(
                    due,
                )
                .order_by(last_seq, Conversation.id)
                .limit(1)
            ).one_or_none()

    def index_once(self, *, immediate: bool = False) -> bool:
        """提交一批片段并推进游标，保留不变片段的向量。"""
        self._reset_dirty()
        pending = self._pending(immediate = immediate)
        if pending is None:
            return False
        conversation_id, after = pending
        with self.database.session() as session:
            boundaries = tuple(
                session.scalars(
                    statement = select(GroupBoundary.seq)
                    .where(GroupBoundary.group_id == conversation_id)
                    .order_by(GroupBoundary.seq)
                )
            )
            batch = list(
                session.scalars(
                    statement = select(Message)
                    .join(Conversation, Conversation.id == Message.conversation_id)
                    .outerjoin(Role, Role.id == Conversation.role_id)
                    .where(Message.conversation_id == conversation_id, Message.seq > after, self._eligible(Message.seq))
                    .order_by(Message.seq)
                    .limit(self.options.index_batch_size)
                )
            )
            if not batch:
                return False
            last = session.scalar(
                statement = select(SearchChunk)
                .where(SearchChunk.conversation_id == conversation_id)
                .order_by(SearchChunk.ordinal.desc())
                .limit(1)
            )
            previous = []
            if last is not None:
                rows = session.execute(
                    statement = select(ChunkSource, MemoryText.body, Message.seq, Message.created_at)
                    .join(MemoryText, MemoryText.message_id == ChunkSource.message_id)
                    .join(Message, Message.id == ChunkSource.message_id)
                    .where(ChunkSource.chunk_id == last.id)
                    .order_by(ChunkSource.position)
                )
                for source, body, seq, created_at in rows:
                    previous.append(
                        Segment(
                            message_id = source.message_id,
                            seq = seq,
                            time = datetime.fromisoformat(created_at),
                            text = body[source.start : source.end],
                            start = source.start,
                            end = source.end,
                            whole = source.start == 0 and source.end == len(body),
                        )
                    )
            attachments = attached(session = session, message_ids = [row.id for row in batch])
        texts = {
            row.id: normalize(memory_body(text = row.text, asset = attachments.get(row.id)))
            for row in batch
        }
        parts = previous.copy()
        budget = self.options.chunk_tokens * 4
        for row in batch:
            body = texts[row.id]
            if body:
                parts.extend(
                    split_message(
                        message_id = row.id,
                        seq = row.seq,
                        time = datetime.fromisoformat(row.created_at),
                        text = body,
                        limit = budget - 1,
                    )
                )
        chunks = group_segments(
            parts = parts,
            budget = budget,
            overlap = self.options.overlap_messages,
            gap = self.options.gap_seconds,
            boundaries = boundaries,
        )
        ordinal = last.ordinal if last is not None else 0
        replace_tail = last is not None and chunks[0] != previous
        if last is not None and not replace_tail:
            chunks = chunks[1:]
            ordinal += 1
        bodies = ['\n'.join(part.text for part in chunk) for chunk in chunks]
        keywords = [' '.join(terms(body)) for body in bodies]
        with self.database.session(write = True) as session:
            if session.scalar(statement = select(Message.id)
                .join(Conversation, Conversation.id == Message.conversation_id)
                .outerjoin(Role, Role.id == Conversation.role_id)
                .where(Message.id == batch[-1].id, self._eligible(Message.seq))) is None:
                return False
            if replace_tail:
                session.execute(
                    statement = text('DELETE FROM memory_fts WHERE rowid = :id'),
                    params = {'id': last.id},
                )
                session.execute(statement = delete(SearchChunk).where(SearchChunk.id == last.id))
            session.add_all(
                instances = [MemoryText(message_id = key, body = value) for key, value in texts.items()]
            )
            session.flush()
            for position, (chunk, body, tokens) in enumerate(
                zip(chunks, bodies, keywords), start = ordinal
            ):
                record = SearchChunk(
                    conversation_id = conversation_id,
                    ordinal = position,
                    first_seq = chunk[0].seq,
                    last_seq = chunk[-1].seq,
                    body = body,
                    tokens = (units(body) + 3) // 4,
                )
                session.add(instance = record)
                session.flush()
                session.add_all(
                    instances = [
                        ChunkSource(
                            chunk_id = record.id,
                            position = index,
                            message_id = item.message_id,
                            start = item.start,
                            end = item.end,
                        )
                        for index, item in enumerate(chunk)
                    ]
                )
                session.execute(
                    statement = text('INSERT INTO memory_fts(rowid, tokens) VALUES (:id, :tokens)'),
                    params = {'id': record.id, 'tokens': tokens},
                )
            session.merge(
                instance = IndexProgress(conversation_id = conversation_id, last_seq = batch[-1].seq)
            )
        return True

    def _unencoded(self, *, limit: int, deferred: tuple[str, ...]) -> list[tuple[int, str, str]]:
        payer = case((Conversation.kind == ConversationKind.SHARED, SHARED_INDEX), else_ = Conversation.account_id)
        with self.database.session() as session:
            return list(session.execute(
                    statement = select(SearchChunk.id, SearchChunk.body, payer)
                    .join(Conversation, Conversation.id == SearchChunk.conversation_id)
                    .outerjoin(Role, Role.id == Conversation.role_id)
                    .where(
                        self._eligible(SearchChunk.last_seq),
                        or_(
                            SearchChunk.vector.is_(None),
                            SearchChunk.vector_space.is_distinct_from(self.semantic.vector_space),
                        ),
                        payer.not_in(deferred),
                    )
                    .order_by(SearchChunk.id)
                    .limit(limit)
            ))

    def _eligible(self, sequence):
        role = aliased(Role)
        member_can_read = select(GroupMember.role_id).join(role, role.id == GroupMember.role_id).where(
            GroupMember.group_id == Conversation.id,
            role.state != 'revoked',
            or_(GroupMember.active.is_(True), sequence <= GroupMember.history_until),
        ).correlate(Conversation, Message, SearchChunk).exists()
        return or_(
            (Conversation.kind == ConversationKind.PRIVATE) & (Role.state != 'revoked'),
            Conversation.kind.in_((ConversationKind.GROUP, ConversationKind.SHARED)) & member_can_read,
        )

    def _batch_current(self, *, session: Session, batch: list[tuple[int, str]]) -> bool:
        keys = [chunk_id for chunk_id, _ in batch]
        current = dict(session.execute(statement = select(SearchChunk.id, SearchChunk.body)
            .join(Conversation, Conversation.id == SearchChunk.conversation_id)
            .outerjoin(Role, Role.id == Conversation.role_id)
            .where(SearchChunk.id.in_(keys), self._eligible(SearchChunk.last_seq))).tuples().all())
        return current == dict(batch)

    def _write_vectors(self, *, entries: list[tuple[int, str]], vectors: list[bytes]) -> None:
        with self.database.session(write = True) as session:
            if not self._batch_current(session = session, batch = entries):
                return
            for (chunk_id, body), vector in zip(entries, vectors, strict = True):
                row = session.get(entity = SearchChunk, ident = chunk_id)
                row.vector = vector
                row.vector_space = self.semantic.vector_space

    async def encode_once(self) -> bool:
        """补齐已分词片段的向量。"""
        if self.semantic is None:
            return False
        entries = await asyncio.to_thread(
            self._unencoded, limit = self.semantic.config.batch_size, deferred = self.encoding.deferred(),
        )
        if not entries:
            return False
        account_id = entries[0][2]
        batch = [(entry[0], entry[1]) for entry in entries if entry[2] == account_id]
        vectors = await self.encoding.encode(
            semantic = self.semantic, account_id = account_id, texts = [body for _, body in batch],
            current = lambda session: self._batch_current(session = session, batch = batch),
        )
        if vectors is not None:
            await asyncio.to_thread(self._write_vectors, entries = batch, vectors = vectors)
        return True

    async def serve(self) -> None:
        """逐批编入，语义暂时不可用时继续维护关键词索引。"""
        while True:
            indexed = await asyncio.to_thread(self.index_once)
            encoded = await self.encode_once()
            if not indexed and not encoded:
                await asyncio.sleep(delay = self.options.poll_seconds)
