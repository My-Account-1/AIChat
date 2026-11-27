"""私聊与群聊检索、身份过滤和附近记录展开。"""

import asyncio
from collections.abc import Callable
from dataclasses import dataclass, replace
from datetime import UTC
from typing import Literal

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, model_validator
from sqlalchemy import and_, bindparam, column, func, literal_column, or_, select, table
from sqlalchemy.orm import Session

from aichat.adapters.credentials import CredentialFailure
from aichat.adapters.dashscope import DashScope, RetrievalUnavailable
from aichat.modules.moments.memory import SOURCE, MomentMemory
from aichat.config import MemoryOptions
from aichat.modules.accounts import AccountError
from aichat.modules.chat.messages import message_payloads
from aichat.modules.media.assets import memory_body
from aichat.modules.groups.relations import model_roster
from aichat.modules.memory.scope import Access, MemoryScope, access, invalidate_memory, query_validator, sources
from aichat.storage.groups import GroupName
from aichat.modules.memory.text import keyword_excerpt, normalize, terms
from aichat.storage.database import Database
from aichat.storage.memory import (
    ChunkSource,
    IndexProgress,
    MemoryText,
    MessageMention,
    MessageReference,
    MemorySourceSetting,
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
    """语义查询按相关性找命中，关键词和空查询按记录序号翻页。"""

    query: str = Field(default = '', max_length = 1500)
    mode: Literal['semantic', 'keyword'] = 'semantic'
    conversation_id: str | None = Field(default = None, max_length = 64)
    before: int | None = Field(default = None, ge = 1)
    limit: int = Field(default = 8, ge = 1, le = 50)


@dataclass(frozen = True)
class Match:
    """一个满足结构条件的原消息切片。"""

    row: Message
    excerpt: str
    start: int
    end: int


@dataclass(frozen = True)
class Candidates:
    """记录候选顺序、文字命中及无需重排即可采用的候选。"""

    parts: list[list[Match]]
    lexical: set[int]
    ranked_locally: list[list[Match]]


def chunk_conditions(*, allowed: Access, request: SearchRequest, excluded: set[str]) -> list:
    """同一组原消息条件服务可用性检查、排序和正文恢复。"""
    conditions = request.predicates()
    if allowed.cutoff is not None:
        conditions.append(Message.seq <= allowed.cutoff)
    if excluded:
        conditions.append(Message.id.not_in(excluded))
    if request.before is not None:
        conditions.append(Message.seq < request.before)
    return conditions


def chunk_sources(*conditions):
    """以原消息限定片段的来源。"""
    return select(ChunkSource).join(Message, Message.id == ChunkSource.message_id).where(*conditions)


def eligible_chunks(*, allowed: Access, conditions: list):
    """整段可见性与片段中可用于查询的来源分别限定。"""
    source = chunk_sources(ChunkSource.chunk_id == SearchChunk.id, *conditions)
    base = select(SearchChunk.id).where(
        SearchChunk.conversation_id == allowed.conversation_id,
        source.correlate(SearchChunk).exists(),
    )
    if allowed.cutoff is not None:
        base = base.where(SearchChunk.last_seq <= allowed.cutoff)
    return base


def chunk_parts(*, session: Session, ids: list[int], conditions: list) -> dict[int, list[Match]]:
    """从候选中恢复实际参与检索的文字及原记录。"""
    rows = session.execute(statement = chunk_sources(ChunkSource.chunk_id.in_(ids), *conditions)
        .add_columns(Message, MemoryText.body)
        .join(MemoryText, MemoryText.message_id == Message.id)
        .order_by(ChunkSource.chunk_id, ChunkSource.position))
    parts = {key: [] for key in ids}
    for source, row, body in rows:
        parts[source.chunk_id].append(Match(
            row = row,
            excerpt = body[source.start : source.end],
            start = source.start,
            end = source.end,
        ))
    return parts


class Memory:
    """接口与模型经同一个角色范围检索和展开。"""

    def __init__(self, *, database: Database, options: MemoryOptions, semantic: DashScope | None):
        self.database = database
        self.options = options
        self.semantic = semantic
        self.moments = MomentMemory(database = database, options = options, semantic = semantic)

    def sources(self, *, scope: MemoryScope) -> list[dict]:
        with self.database.session() as session:
            return sources(session = session, scope = scope)

    def set_cross_access(self, *, scope: MemoryScope, allowed: bool) -> dict:
        with self.database.session(write = True) as session:
            source = next((
                item for item in sources(session = session, scope = scope) if item['id'] == scope.conversation_id
            ), None)
            if source is None:
                raise AccountError(message = '找不到该记忆来源', status = 404)
            session.merge(instance = MemorySourceSetting(
                role_id = scope.role_id, source_id = source['id'], allowed = allowed,
            ))
            if source['cross_allowed'] != allowed:
                invalidate_memory(session = session, role = session.get(entity = Role, ident = scope.role_id))
            return source | {'cross_allowed': allowed}

    def _semantic_status(self, *, scope: MemoryScope) -> str | None:
        """报告语义服务可用性及共享群的向量索引覆盖。"""
        if scope.conversation_id == SOURCE:
            return 'keyword_only' if self.semantic is None else None
        with self.database.session() as session:
            allowed = access(session = session, scope = scope)
            if self.semantic is None:
                return 'keyword_only'
            if not allowed.shared:
                return None
            unavailable = (
                not self.semantic.credentials.shared_index().available or self.semantic.shared_index_failed
            )
            vectors = select(SearchChunk.vector).where(SearchChunk.conversation_id == allowed.conversation_id)
            if allowed.cutoff is not None:
                vectors = vectors.where(SearchChunk.last_seq <= allowed.cutoff)
            current = SearchChunk.vector_space.is_not_distinct_from(self.semantic.vector_space)
            if session.scalar(statement = vectors.where(current, SearchChunk.vector.is_not(None)).limit(1)) is None:
                return 'keyword_only' if unavailable else 'pending'
            if session.scalar(statement = vectors.with_only_columns(SearchChunk.id)
                              .where(or_(~current, SearchChunk.vector.is_(None))).limit(1)) is not None:
                return 'partial_unavailable' if unavailable else 'partial'
            return 'ready'

    def _records(self, *, session: Session, rows: list[Message], allowed: Access) -> list[dict]:
        values = message_payloads(session = session, rows = rows)
        role_ids = {row.sender_id for row in rows if row.sender_kind == 'role'}
        revoked = (
            set(
                session.scalars(
                    statement = select(Role.id).where(
                        Role.id.in_(role_ids),
                        Role.state == 'revoked',
                    )
                )
            )
            if role_ids
            else set()
        )
        for value in values:
            value['text'] = memory_body(text = value['text'], asset = value['asset'])
            value['source'] = 'shared_chat' if allowed.shared else 'group_chat' if allowed.room else 'private_chat'
            value['source_title'] = allowed.title
            value['sender_revoked'] = value['sender_id'] in revoked
        return values

    def page(
        self, *, scope: MemoryScope, request: SearchRequest, excluded: set[str] | None = None
    ) -> dict:
        """浏览本角色正式记录，索引进度独立返回。"""
        status = self._semantic_status(scope = scope)
        return self._source_page(scope = scope, request = request, excluded = excluded) | {
            'semantic_status': status,
        }

    def _source_page(
        self, *, scope: MemoryScope, request: SearchRequest, excluded: set[str] | None
    ) -> dict:
        if scope.conversation_id == SOURCE:
            return self.moments.page(scope = scope, request = request, excluded = excluded)
        with self.database.session() as session:
            allowed = access(session = session, scope = scope)
            statement = allowed.messages().where(*request.predicates())
            if request.mode == 'keyword' and request.query.strip():
                term = func.search_fold(request.query.strip())
                statement = statement.where(or_(
                    func.instr(func.search_fold(Message.text), term) > 0,
                    select(MemoryText.message_id).where(
                        MemoryText.message_id == Message.id,
                        func.instr(func.search_fold(MemoryText.body), term) > 0,
                    ).exists(),
                ))
            if request.before is not None:
                statement = statement.where(Message.seq < request.before)
            if excluded:
                statement = statement.where(Message.id.not_in(excluded))
            rows = list(
                session.scalars(
                    statement = statement.order_by(Message.seq.desc()).limit(request.limit + 1)
                )
            )
            progress = session.get(entity = IndexProgress, ident = allowed.conversation_id)
            records = rows[: request.limit]
            values = self._records(session = session, rows = records, allowed = allowed)
            if request.mode == 'keyword' and request.query.strip():
                derived = dict(session.execute(statement = select(MemoryText.message_id, MemoryText.body).where(
                    MemoryText.message_id.in_([row.id for row in records]),
                )).all())
                for value in values:
                    excerpt = keyword_excerpt(body = value['text'], query = request.query)
                    if excerpt is None and value['id'] in derived:
                        excerpt = keyword_excerpt(body = derived[value['id']], query = request.query)
                    if excerpt is not None:
                        value['excerpt'] = excerpt
            return {
                'records': values,
                'next_before': records[-1].seq if len(rows) > request.limit else None,
                'indexed_through': (
                    min(progress.last_seq, allowed.cutoff)
                    if progress and allowed.cutoff is not None
                    else progress.last_seq if progress else 0
                ),
            }

    def expand(
        self, *, scope: MemoryScope, message_id: str, before: int = 5, after: int = 5
    ) -> dict:
        """以原消息 ID 定位同会话邻近记录。"""
        if scope.conversation_id == SOURCE:
            return self.moments.expand(scope = scope, message_id = message_id, before = before, after = after)
        with self.database.session() as session:
            allowed = access(session = session, scope = scope)
            query = allowed.messages()
            anchor = session.scalar(statement = query.where(Message.id == message_id))
            if anchor is None:
                raise AccountError(message = '找不到这条交流记录', status = 404)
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
            records = self._records(
                session = session, rows = [*reversed(earlier), anchor, *later], allowed = allowed
            )
            return {'anchor_id': anchor.id, 'records': records}

    def resolve_name(self, *, scope: MemoryScope, name: str) -> list[dict]:
        """在同一范围内读取名称快照与群昵称历史。"""
        if scope.conversation_id == SOURCE:
            return self.moments.resolve_name(scope = scope, name = name)
        with self.database.session() as session:
            allowed = access(session = session, scope = scope)
            names: dict[str, list[str]] = {}
            kinds: dict[str, str] = {}
            for sender, kind, snapshot in session.execute(
                statement = allowed.messages()
                .with_only_columns(Message.sender_id, Message.sender_kind, Message.sender_name)
                .distinct()
            ):
                kinds[sender] = kind
                names.setdefault(sender, []).append(snapshot)

            if allowed.room:
                group_names = select(GroupName).where(GroupName.group_id == allowed.conversation_id)
                if allowed.cutoff_time:
                    group_names = group_names.where(GroupName.recorded_at <= allowed.cutoff_time)
                for item in session.scalars(statement = group_names.order_by(GroupName.id)):
                    kinds.setdefault(item.sender_id, 'role' if session.get(entity = Role, ident = item.sender_id) else 'user')
                    names.setdefault(item.sender_id, []).append(item.name)
                if allowed.cutoff is None:
                    for entry in model_roster(
                        session = session, room = allowed.room, account_id = scope.account_id
                    ):
                        kinds[entry['id']] = entry['kind']
                        names.setdefault(entry['id'], []).append(entry['name'])
            else:
                user = session.get(entity = Account, ident = scope.account_id)
                role = allowed.role
                kinds.update({user.id: 'user', role.id: 'role'})
                history = session.scalars(
                    statement = select(RoleName.name).where(RoleName.role_id == role.id)
                )
                names.setdefault(user.id, []).append(user.nickname)
                names.setdefault(role.id, []).extend([*history, role.config['nickname']])

            lookup = normalize(name).casefold()
            return [
                {
                    'sender_id': sender,
                    'sender_kind': kinds[sender],
                    'name': aliases[-1],
                    'aliases': list(dict.fromkeys(aliases)),
                }
                for sender, aliases in names.items()
                if any(normalize(alias).casefold() == lookup for alias in aliases)
            ]

    def _candidates(
        self,
        *,
        scope: MemoryScope,
        request: SearchRequest,
        query_terms: set[str],
        vector: bytes | None,
        excluded: set[str],
    ) -> Candidates:
        with self.database.session() as session:
            allowed = access(session = session, scope = scope)
            conditions = chunk_conditions(allowed = allowed, request = request, excluded = excluded)
            base = eligible_chunks(allowed = allowed, conditions = conditions)
            n = self.options.candidates
            lexical = []
            by_chunk = {}
            if query_terms:
                expression = ' OR '.join(f'"{term}"' for term in sorted(query_terms))
                matches = session.scalars(statement = base.join(FTS, FTS.c.rowid == SearchChunk.id)
                    .where(FTS.c.tokens.match(expression))
                    .order_by(func.bm25(literal_column('memory_fts')), SearchChunk.id.desc())
                    .execution_options(yield_per = n))
                for batch in matches.partitions(n):
                    for key, parts in chunk_parts(session = session, ids = batch, conditions = conditions).items():
                        if query_terms.intersection(terms('\n'.join(item.excerpt for item in parts))):
                            lexical.append(key)
                            by_chunk[key] = parts
                            if len(lexical) == n:
                                break
                    if len(lexical) == n:
                        break
                matches.close()
            semantic = []
            complete = []
            if vector is not None:
                distance = func.vec_distance_cosine(
                    SearchChunk.vector, bindparam('vector', value = vector)
                )
                nearest = base.where(
                    SearchChunk.vector.is_not(None),
                    SearchChunk.vector_space == self.semantic.vector_space,
                    distance <= 1 - self.options.semantic_min_similarity,
                ).order_by(distance, SearchChunk.id.desc())
                outside = (
                    chunk_sources(ChunkSource.chunk_id == SearchChunk.id, ~and_(*conditions))
                    .correlate(SearchChunk)
                    .exists()
                ) if conditions else None
                whole = nearest.where(~outside) if outside is not None else nearest
                complete = list(session.scalars(statement = whole.limit(n)))
                semantic = complete.copy()
                if outside is not None and len(complete) < n:
                    semantic.extend(session.scalars(statement = nearest.where(outside).limit(n - len(complete))))
                by_chunk.update(chunk_parts(
                    session = session, ids = [key for key in semantic if key not in by_chunk], conditions = conditions,
                ))
        # 词项权重只由真正命中筛选条件的正文计算。
        chunk_terms = {
            key: set(terms('\n'.join(item.excerpt for item in parts))) & query_terms
            for key, parts in by_chunk.items()
        }
        fused = {}
        for ranking in (lexical, semantic):
            for rank, key in enumerate(ranking, start = 1):
                fused[key] = fused.get(key, 0) + 1 / (40 + rank)
        ordered = sorted(fused, key = lambda key: (-fused[key], -by_chunk[key][-1].row.seq, key))
        rerank = ordered[: self.options.rerank_candidates]
        local = [key for key in ordered if chunk_terms[key] or key in complete][: self.options.rerank_candidates]
        return Candidates(
            parts = [by_chunk[key] for key in rerank],
            lexical = {index for index, key in enumerate(rerank) if chunk_terms[key]},
            ranked_locally = [by_chunk[key] for key in local],
        )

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
            allowed = access(session = session, scope = scope)
            seen = set(excluded)
            result = []
            for parts in ranked:
                matches = {}
                for item in sorted(
                    parts, key = lambda item: -len(query_terms & set(terms(item.excerpt)))
                ):
                    if item.row.id not in seen and (
                        allowed.cutoff is None or item.row.seq <= allowed.cutoff
                    ):
                        matches.setdefault(item.row.id, item)
                if not matches:
                    continue
                anchor = next(iter(matches.values())).row
                query = allowed.messages()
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
                records = self._records(session = session, rows = rows, allowed = allowed)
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
        self, *, scope: MemoryScope, request: SearchRequest, excluded: set[str] | None = None,
        task_id: str | None = None, keyword_page_fallback: bool = False,
    ) -> dict:
        """有语义向量时返回带上下文的命中，手动搜索可直接取得降级后的关键词页。"""
        if request.conversation_id is not None:
            scope = replace(scope, conversation_id = request.conversation_id)
        query = normalize(request.query)
        if not query or request.mode == 'keyword':
            return await asyncio.to_thread(
                self.page, scope = scope, request = request, excluded = excluded
            )
        validate = None
        if task_id is None:
            with self.database.session() as session:
                validate = query_validator(session = session, scope = scope)
        result = await self._semantic_search(
            scope = scope, request = request, query = query, excluded = excluded,
            task_id = task_id, validate = validate, keyword_page_fallback = keyword_page_fallback,
        )
        if validate is not None:
            with self.database.session() as session:
                validate(session)
        return result

    async def _semantic_search(
        self, *, scope: MemoryScope, request: SearchRequest, query: str, excluded: set[str] | None,
        task_id: str | None, validate: Callable[[Session], None] | None, keyword_page_fallback: bool,
    ) -> dict:
        status = await asyncio.to_thread(self._semantic_status, scope = scope)
        can_embed = self.semantic is not None and status not in ('keyword_only', 'pending')
        if (can_embed or not keyword_page_fallback) and not await asyncio.to_thread(
            self.available, scope = scope, excluded = excluded, request = request,
        ):
            if not keyword_page_fallback:
                return {'hits': [], 'semantic_status': status, 'keyword_fallback': not can_embed}
            can_embed = False
        vector = None
        query_error = None
        if can_embed:
            try:
                (vector,) = await self.semantic.embed(
                    texts = [query], kind = 'query', account_id = scope.account_id, task_id = task_id,
                    validate = validate,
                )
            except (CredentialFailure, RetrievalUnavailable) as error:
                query_error = str(error)
        if keyword_page_fallback and vector is None:
            page = await asyncio.to_thread(
                self._source_page,
                scope = scope,
                request = request.model_copy(update = {'mode': 'keyword'}),
                excluded = excluded,
            )
            return page | {
                'semantic_status': status,
                'query_error': query_error,
                'keyword_fallback': True,
            }
        if scope.conversation_id == SOURCE:
            result = await self.moments.search_hits(
                scope = scope,
                request = request,
                query = query,
                vector = vector,
                excluded = excluded,
                task_id = task_id,
                validate = validate,
                query_error = query_error,
            )
            return result | {'semantic_status': status}
        query_terms = set(await asyncio.to_thread(terms, query))
        candidates = await asyncio.to_thread(
            self._candidates,
            scope = scope,
            request = request,
            query_terms = query_terms,
            vector = vector,
            excluded = excluded or set(),
        )
        ranked = candidates.ranked_locally
        if candidates.parts and vector is not None:
            try:
                scores = await self.semantic.rerank(
                    query = query,
                    texts = ['\n'.join(item.excerpt for item in parts) for parts in candidates.parts],
                    account_id = scope.account_id,
                    task_id = task_id,
                    validate = validate,
                )
                ranked = [
                    candidates.parts[index]
                    for index in sorted(scores, key = lambda key: (-scores[key], key))
                    if scores[index] >= self.options.rerank_min_score or index in candidates.lexical
                ]
            except (CredentialFailure, RetrievalUnavailable) as error:
                query_error = str(error)
        hits = await asyncio.to_thread(
            self._hits,
            scope = scope,
            ranked = ranked,
            query_terms = query_terms,
            excluded = excluded or set(),
            limit = request.limit,
        )
        return {
            'hits': hits,
            'semantic_status': status,
            'query_error': query_error,
            'keyword_fallback': vector is None,
        }

    def available(
        self, *, scope: MemoryScope, excluded: set[str] | None = None, request: SearchRequest | None = None,
    ) -> bool:
        """只有可检索的片段才需要发起外部查询。"""
        request = request or SearchRequest()
        if scope.conversation_id == SOURCE:
            return self.moments.available(scope = scope, request = request, excluded = excluded)
        with self.database.session() as session:
            allowed = access(session = session, scope = scope)
            conditions = chunk_conditions(
                allowed = allowed, request = request, excluded = excluded or set(),
            )
            query = eligible_chunks(allowed = allowed, conditions = conditions)
            return session.scalar(statement = query.limit(1)) is not None
