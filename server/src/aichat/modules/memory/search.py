"""共享私聊检索、身份过滤和原始记录展开。"""

import asyncio
from dataclasses import dataclass
from datetime import UTC

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, model_validator
from sqlalchemy import bindparam, column, func, literal_column, select, table
from sqlalchemy.orm import Session

from aichat.adapters.dashscope import DashScope, RetrievalUnavailable
from aichat.config import MemoryOptions
from aichat.modules.accounts import AccountError
from aichat.modules.memory.text import normalize, terms
from aichat.storage.database import Database
from aichat.storage.memory import (
    ChunkSource,
    IndexProgress,
    MemoryText,
    MessageMention,
    MessageReference,
    SearchChunk,
)
from aichat.storage.tables import Account, Message, Role, RoleName

FTS = table('memory_fts', column('rowid'), column('tokens'))


class SearchFilters(BaseModel):
    """结构条件匹配原消息，人物关联使用稳定 ID。"""

    model_config = ConfigDict(extra = 'forbid')
    sender_id: str | None = Field(default = None, max_length = 64)
    mentioned_id: str | None = Field(default = None, max_length = 64)
    reference_id: str | None = Field(default = None, max_length = 64)
    start: AwareDatetime | None = None
    end: AwareDatetime | None = None

    @model_validator(mode = 'after')
    def time_order(self):
        if self.start is not None and self.end is not None and self.start >= self.end:
            raise ValueError('结束时间须晚于开始时间')
        return self

    def predicates(self) -> list:
        result = []
        if self.sender_id:
            result.append(Message.sender_id == self.sender_id)
        if self.mentioned_id:
            result.append(
                select(MessageMention.message_id)
                .where(
                    MessageMention.message_id == Message.id,
                    MessageMention.target_id == self.mentioned_id,
                )
                .exists()
            )
        if self.reference_id:
            result.append(
                select(MessageReference.message_id)
                .where(
                    MessageReference.message_id == Message.id,
                    MessageReference.target_id == self.reference_id,
                )
                .exists()
            )
        if self.start is not None:
            result.append(Message.created_at >= self.start.astimezone(UTC).isoformat())
        if self.end is not None:
            result.append(Message.created_at < self.end.astimezone(UTC).isoformat())
        return result


class SearchRequest(SearchFilters):
    """有查询时按相关性返回，无查询时按时间翻页。"""

    query: str = Field(default = '', max_length = 1500)
    before: int | None = Field(default = None, ge = 1)
    limit: int = Field(default = 8, ge = 1, le = 50)


@dataclass(frozen = True)
class MemoryScope:
    """只由认证会话或正在执行的回复任务提供。"""

    account_id: str
    role_id: str


@dataclass(frozen = True)
class Match:
    """一个满足结构条件的原消息切片。"""

    row: Message
    excerpt: str
    start: int
    end: int


class Memory:
    """接口与模型经同一个角色范围检索和展开。"""

    def __init__(self, *, database: Database, options: MemoryOptions, semantic: DashScope | None):
        self.database = database
        self.options = options
        self.semantic = semantic

    def _role(self, *, session: Session, scope: MemoryScope) -> Role:
        role = session.scalar(
            statement = select(Role).where(
                Role.id == scope.role_id, Role.account_id == scope.account_id
            )
        )
        if role is None or role.state == 'revoked':
            raise AccountError(message = '找不到该角色的记忆', status = 404)
        return role

    def _records(self, *, session: Session, rows: list[Message]) -> list[dict]:
        ids = [row.id for row in rows]
        references = dict(
            session.execute(
                statement = select(MessageReference.message_id, MessageReference.target_id).where(
                    MessageReference.message_id.in_(ids)
                )
            ).all()
        )
        mentions = {}
        for source, target in session.execute(
            statement = select(MessageMention.message_id, MessageMention.target_id).where(
                MessageMention.message_id.in_(ids)
            )
        ):
            mentions.setdefault(source, []).append(target)
        return [
            {
                'id': row.id,
                'seq': row.seq,
                'conversation_id': row.conversation_id,
                'sender_id': row.sender_id,
                'sender_kind': row.sender_kind,
                'sender_name': row.sender_name,
                'created_at': row.created_at,
                'text': row.text,
                'source': 'private_chat',
                'reference_id': references.get(row.id),
                'mentioned_ids': mentions.get(row.id, []),
            }
            for row in rows
        ]

    def page(
        self, *, scope: MemoryScope, request: SearchRequest, excluded: set[str] | None = None
    ) -> dict:
        """浏览本角色正式记录，索引进度独立返回。"""
        with self.database.session() as session:
            role = self._role(session = session, scope = scope)
            statement = select(Message).where(
                Message.conversation_id == role.conversation_id, *request.predicates()
            )
            if request.before is not None:
                statement = statement.where(Message.seq < request.before)
            if excluded:
                statement = statement.where(Message.id.not_in(excluded))
            rows = list(
                session.scalars(
                    statement = statement.order_by(Message.seq.desc()).limit(request.limit + 1)
                )
            )
            progress = session.get(entity = IndexProgress, ident = role.conversation_id)
            records = rows[: request.limit]
            return {
                'records': self._records(session = session, rows = records),
                'next_before': records[-1].seq if len(rows) > request.limit else None,
                'indexed_through': progress.last_seq if progress else 0,
            }

    def expand(
        self, *, scope: MemoryScope, message_id: str, before: int = 5, after: int = 5
    ) -> dict:
        """以原消息 ID 定位同会话邻近记录。"""
        with self.database.session() as session:
            role = self._role(session = session, scope = scope)
            query = select(Message).where(Message.conversation_id == role.conversation_id)
            anchor = session.scalar(statement = query.where(Message.id == message_id))
            if anchor is None:
                raise AccountError(message = '找不到这条私聊记录', status = 404)
            earlier = list(
                session.scalars(
                    statement = query.where(Message.seq < anchor.seq)
                    .order_by(Message.seq.desc())
                    .limit(before)
                )
            )
            later = list(
                session.scalars(
                    statement = query.where(Message.seq > anchor.seq)
                    .order_by(Message.seq)
                    .limit(after)
                )
            )
            records = self._records(session = session, rows = [*reversed(earlier), anchor, *later])
            return {'anchor_id': anchor.id, 'records': records}

    def resolve_name(self, *, scope: MemoryScope, name: str) -> list[dict]:
        """在此私聊的当前名、曾用名与发送快照中解析身份。"""
        with self.database.session() as session:
            role = self._role(session = session, scope = scope)
            user = session.get(entity = Account, ident = scope.account_id)
            role_names = list(
                session.scalars(statement = select(RoleName.name).where(RoleName.role_id == role.id))
            )
            snapshots = session.execute(
                statement = select(Message.sender_id, Message.sender_name)
                .where(Message.conversation_id == role.conversation_id)
                .distinct()
            ).all()
            lookup = normalize(name).casefold()
            result = []
            for sender, kind, current, aliases in (
                (role.id, 'role', role.config['nickname'], role_names),
                (user.id, 'user', user.nickname, []),
            ):
                names = list(
                    dict.fromkeys(
                        [current, *aliases, *(s for key, s in snapshots if key == sender)]
                    )
                )
                if any(normalize(item).casefold() == lookup for item in names):
                    result.append(
                        {
                            'sender_id': sender,
                            'sender_kind': kind,
                            'name': current,
                            'aliases': names,
                        }
                    )
            return result

    def _candidates(
        self,
        *,
        scope: MemoryScope,
        request: SearchRequest,
        query_terms: set[str],
        vector: bytes | None,
        excluded: set[str],
    ) -> tuple[list[list[Match]], set[int]]:
        with self.database.session() as session:
            role = self._role(session = session, scope = scope)
            conditions = request.predicates()
            if excluded:
                conditions.append(Message.id.not_in(excluded))
            if request.before is not None:
                conditions.append(Message.seq < request.before)
            valid_source = (
                select(ChunkSource.chunk_id)
                .join(Message, Message.id == ChunkSource.message_id)
                .where(ChunkSource.chunk_id == SearchChunk.id, *conditions)
                .correlate(SearchChunk)
                .exists()
            )
            base = select(SearchChunk.id).where(
                SearchChunk.conversation_id == role.conversation_id,
                valid_source,
            )
            n = self.options.candidates
            lexical = []
            if query_terms:
                expression = ' OR '.join(f'"{term}"' for term in sorted(query_terms))
                lexical = list(
                    session.scalars(
                        statement = base.join(FTS, FTS.c.rowid == SearchChunk.id)
                        .where(FTS.c.tokens.match(expression))
                        .order_by(func.bm25(literal_column('memory_fts')), SearchChunk.id.desc())
                        .limit(n)
                    )
                )
            semantic = []
            if vector is not None:
                distance = func.vec_distance_cosine(
                    SearchChunk.vector, bindparam('vector', value = vector)
                )
                semantic = list(
                    session.scalars(
                        statement = base.where(
                            SearchChunk.vector.is_not(None),
                            distance <= 1 - self.options.semantic_min_similarity,
                        )
                        .order_by(distance, SearchChunk.id.desc())
                        .limit(n)
                    )
                )
            ids = set(lexical) | set(semantic)
            if not ids:
                return [], set()
            by_chunk = {key: [] for key in ids}
            rows = session.execute(
                statement = select(ChunkSource, Message, MemoryText.body)
                .join(Message, Message.id == ChunkSource.message_id)
                .join(MemoryText, MemoryText.message_id == Message.id)
                .where(ChunkSource.chunk_id.in_(ids), *conditions)
                .order_by(ChunkSource.chunk_id, ChunkSource.position)
            )
            for source, row, body in rows:
                by_chunk[source.chunk_id].append(
                    Match(
                        row = row,
                        excerpt = body[source.start : source.end],
                        start = source.start,
                        end = source.end,
                    )
                )
        # 词项权重只由真正命中筛选条件的正文计算。
        chunk_terms = {
            key: set(terms('\n'.join(item.excerpt for item in parts))) & query_terms
            for key, parts in by_chunk.items()
        }
        fused = {}
        for ranking in ([key for key in lexical if chunk_terms[key]], semantic):
            for rank, key in enumerate(ranking, start = 1):
                fused[key] = fused.get(key, 0) + 1 / (40 + rank)
        ordered = sorted(fused, key = lambda key: (-fused[key], -by_chunk[key][-1].row.seq, key))[
            : self.options.rerank_candidates
        ]
        return [by_chunk[key] for key in ordered], {
            index for index, key in enumerate(ordered) if chunk_terms[key]
        }

    def _hits(
        self,
        *,
        scope: MemoryScope,
        ranked: list[list[Match]],
        query_terms: set[str],
        excluded: set[str],
        limit: int,
    ) -> list[dict]:
        with self.database.session() as session:
            role = self._role(session = session, scope = scope)
            seen = set(excluded)
            result = []
            for parts in ranked:
                matches = {}
                for item in sorted(
                    parts, key = lambda item: -len(query_terms & set(terms(item.excerpt)))
                ):
                    if item.row.id not in seen:
                        matches.setdefault(item.row.id, item)
                if not matches:
                    continue
                anchor = next(iter(matches.values())).row
                query = select(Message).where(Message.conversation_id == role.conversation_id)
                n = self.options.neighbors
                earlier = list(
                    session.scalars(
                        statement = query.where(Message.seq < anchor.seq)
                        .order_by(Message.seq.desc())
                        .limit(n)
                    )
                )
                later = list(
                    session.scalars(
                        statement = query.where(Message.seq > anchor.seq)
                        .order_by(Message.seq)
                        .limit(n)
                    )
                )
                rows = sorted(
                    {
                        row.id: row
                        for row in [*(item.row for item in matches.values()), *earlier, *later]
                        if row.id not in seen
                    }.values(),
                    key = lambda row: row.seq,
                )
                records = self._records(session = session, rows = rows)
                for record in records:
                    item = matches.get(record['id'])
                    record['match'] = item is not None
                    if item is not None:
                        record.update(excerpt = item.excerpt, start = item.start, end = item.end)
                seen.update(record['id'] for record in records if record['match'])
                result.append({'anchor_id': anchor.id, 'records': records})
                if len(result) == limit:
                    break
            background = set()
            for hit in result:
                records = []
                for record in hit['records']:
                    if record['match']:
                        records.append(record)
                    elif record['id'] not in seen and record['id'] not in background:
                        background.add(record['id'])
                        records.append(record)
                hit['records'] = records
            return result

    async def search(
        self, *, scope: MemoryScope, request: SearchRequest, excluded: set[str] | None = None
    ) -> dict:
        """融合词项、向量和重排，以原消息 ID 还原和去重。"""
        query = normalize(request.query)
        if not query:
            return await asyncio.to_thread(
                self.page, scope = scope, request = request, excluded = excluded
            )
        if not await asyncio.to_thread(self.available, scope = scope, excluded = excluded):
            return {'hits': []}
        query_terms = set(await asyncio.to_thread(terms, query))
        vector = None
        if self.semantic is not None:
            try:
                (vector,) = await self.semantic.embed(texts = [query], kind = 'query')
            except RetrievalUnavailable:
                pass
        candidate_parts, lexical = await asyncio.to_thread(
            self._candidates,
            scope = scope,
            request = request,
            query_terms = query_terms,
            vector = vector,
            excluded = excluded or set(),
        )
        constrained = bool(request.predicates())
        ranked = [
            parts
            for index, parts in enumerate(candidate_parts)
            if not constrained or index in lexical
        ]
        if candidate_parts and vector is not None:
            try:
                scores = await self.semantic.rerank(
                    query = query,
                    texts = ['\n'.join(item.excerpt for item in parts) for parts in candidate_parts],
                )
                ranked = [
                    candidate_parts[index]
                    for index in sorted(scores, key = lambda key: (-scores[key], key))
                    if scores[index] >= self.options.rerank_min_score or index in lexical
                ]
            except RetrievalUnavailable:
                pass
        hits = await asyncio.to_thread(
            self._hits,
            scope = scope,
            ranked = ranked,
            query_terms = query_terms,
            excluded = excluded or set(),
            limit = request.limit,
        )
        return {'hits': hits}

    def available(self, *, scope: MemoryScope, excluded: set[str] | None = None) -> bool:
        """只有可检索的片段才需要发起外部查询。"""
        with self.database.session() as session:
            role = self._role(session = session, scope = scope)
            query = (
                select(ChunkSource.message_id)
                .join(SearchChunk, SearchChunk.id == ChunkSource.chunk_id)
                .where(SearchChunk.conversation_id == role.conversation_id)
            )
            if excluded:
                query = query.where(ChunkSource.message_id.not_in(excluded))
            return session.scalar(statement = query.limit(1)) is not None
