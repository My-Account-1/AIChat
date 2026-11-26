"""按朋友圈受众和冻结范围独立索引动态及评论。"""

import asyncio
from collections.abc import Callable
from datetime import UTC
from typing import TYPE_CHECKING

from sqlalchemy import bindparam, column, delete, func, literal_column, or_, select, table, text
from sqlalchemy.orm import Session

from aichat.adapters.credentials import CredentialFailure
from aichat.adapters.dashscope import DashScope, RetrievalUnavailable
from aichat.config import MemoryOptions
from aichat.modules.accounts import AccountError
from aichat.modules.memory.encoding import IndexEncoding
from aichat.modules.memory.scope import MOMENTS as SOURCE
from aichat.modules.memory.scope import MemoryScope, moment_role
from aichat.modules.memory.text import keyword_excerpt, normalize, terms
from aichat.modules.moments.access import records
from aichat.storage.database import Database
from aichat.storage.moments import MomentIndex, MomentRecord
from aichat.storage.tables import Role

if TYPE_CHECKING:
    from aichat.modules.memory.search import SearchRequest

FTS = table('moment_fts', column('rowid'), column('tokens'))


def body(row: MomentRecord) -> str:
    """图片作为来源信息进入记忆，正文保持原样。"""
    return row.text + ('\n[图片] ×' + str(len(row.images)) if row.images else '')


class MomentMemory:
    """RAG 和邻近记录使用同一个账号、角色和冻结范围。"""

    def __init__(self, *, database: Database, options: MemoryOptions, semantic: DashScope | None):
        self.database = database
        self.options = options
        self.semantic = semantic
        self.encoding = IndexEncoding(retry_seconds = options.retry_seconds)

    def _scope(self, *, session, scope: MemoryScope):
        moment_role(session = session, scope = scope)
        return records(session = session, account_id = scope.account_id, viewer_id = scope.role_id, history = True)

    def _filtered(self, *, session, scope: MemoryScope, request: 'SearchRequest', excluded):
        query = self._scope(session = session, scope = scope)
        if request.sender_id:
            query = query.where(MomentRecord.author_id == request.sender_id)
        if request.mentioned_id:
            mentions = func.json_each(MomentRecord.mentions).table_valued('value')
            query = query.where(select(mentions.c.value).where(mentions.c.value == request.mentioned_id).exists())
        if request.reference_id:
            query = query.where(MomentRecord.reply_to_comment_id == request.reference_id)
        if request.start:
            query = query.where(MomentRecord.created_at >= request.start.astimezone(UTC).isoformat())
        if request.end:
            query = query.where(MomentRecord.created_at < request.end.astimezone(UTC).isoformat())
        if request.before is not None:
            query = query.where(MomentRecord.seq < request.before)
        if excluded:
            query = query.where(MomentRecord.id.not_in(excluded))
        return query

    def _payloads(self, *, session, rows: list[MomentRecord]) -> list[dict]:
        revoked = set(session.scalars(statement = select(Role.id).where(
            Role.id.in_({row.author_id for row in rows}), Role.state == 'revoked',
        )))
        return [{
            'id': row.id, 'seq': row.seq, 'sender_id': row.author_id,
            'sender_kind': 'user' if row.author_id == row.account_id else 'role',
            'sender_name': row.author_name, 'sender_revoked': row.author_id in revoked,
            'text': body(row), 'created_at': row.created_at, 'source': SOURCE,
            'source_title': '朋友圈', 'conversation_id': SOURCE,
            'kind': 'comment' if row.post_id else 'post',
            'post_id': row.post_id or row.id,
            'reference_id': row.reply_to_comment_id,
            'mentioned_ids': row.mentions,
        } for row in rows]

    def page(self, *, scope: MemoryScope, request: 'SearchRequest', excluded = None) -> dict:
        with self.database.session() as session:
            query = self._filtered(session = session, scope = scope, request = request, excluded = excluded)
            if request.mode == 'keyword' and request.query.strip():
                query = query.where(
                    func.instr(func.search_fold(MomentRecord.text), func.search_fold(request.query.strip())) > 0
                )
            rows = list(session.scalars(statement = query.order_by(MomentRecord.seq.desc()).limit(request.limit + 1)))
            values = self._payloads(session = session, rows = rows[:request.limit])
            if request.mode == 'keyword' and request.query.strip():
                for value in values:
                    value['excerpt'] = keyword_excerpt(body = value['text'], query = request.query)
            return {
                'records': values,
                'next_before': rows[request.limit - 1].seq if len(rows) > request.limit else None,
                'semantic_status': 'keyword_only' if self.semantic is None else None,
            }

    def expand(
        self,
        *,
        scope: MemoryScope,
        message_id: str,
        before: int = 5,
        after: int = 5,
        validate: Callable[[Session], None] | None = None,
    ) -> dict:
        """邻近范围始终限定在命中的动态及当时可读的评论。"""
        with self.database.session() as session:
            if validate is not None:
                validate(session)
            base = self._scope(session = session, scope = scope)
            anchor = session.scalar(statement = base.where(MomentRecord.id == message_id))
            if anchor is None:
                raise AccountError(message = '找不到这条朋友圈记录', status = 404)
            root = anchor.post_id or anchor.id
            thread = base.where(MomentRecord.post_id == root)
            earlier = list(session.scalars(statement = thread.where(MomentRecord.seq < anchor.seq)
                .order_by(MomentRecord.seq.desc()).limit(before)))
            later = list(session.scalars(statement = thread.where(MomentRecord.seq > anchor.seq)
                .order_by(MomentRecord.seq).limit(after)))
            rows = [*reversed(earlier), anchor, *later]
            if anchor.post_id:
                rows.insert(0, session.scalar(statement = base.where(MomentRecord.id == root)))
            return {'anchor_id': anchor.id, 'records': self._payloads(session = session, rows = rows)}

    def available(self, *, scope: MemoryScope, excluded = None) -> bool:
        with self.database.session() as session:
            query = self._scope(session = session, scope = scope).join(MomentIndex, MomentIndex.seq == MomentRecord.seq)
            if excluded:
                query = query.where(MomentRecord.id.not_in(excluded))
            return session.scalar(statement = query.limit(1)) is not None

    def resolve_name(self, *, scope: MemoryScope, name: str) -> list[dict]:
        """名称候选仅使用当前角色可以查阅的记录快照。"""
        nickname = normalize(name).casefold()
        with self.database.session() as session:
            query = self._scope(session = session, scope = scope)
            rows = session.execute(statement = query
                .with_only_columns(MomentRecord.author_id, MomentRecord.author_name)
                .order_by(MomentRecord.seq))
            names = {}
            for author, snapshot in rows:
                names.setdefault(author, []).append(snapshot)
            return [
                {
                    'sender_id': author,
                    'sender_kind': 'user' if author == scope.account_id else 'role',
                    'name': aliases[-1],
                    'aliases': list(dict.fromkeys(aliases)),
                }
                for author, aliases in names.items()
                if any(normalize(alias).casefold() == nickname for alias in aliases)
            ]

    def _candidates(self, *, scope: MemoryScope, request: 'SearchRequest', query: str, vector: bytes | None, excluded):
        tokens = set(terms(query))
        with self.database.session() as session:
            base = self._filtered(session = session, scope = scope, request = request, excluded = excluded)
            base = base.join(MomentIndex, MomentIndex.seq == MomentRecord.seq)
            lexical = []
            if tokens:
                expression = ' OR '.join(f'"{token}"' for token in sorted(tokens))
                lexical = list(session.scalars(statement = base.join(FTS, FTS.c.rowid == MomentRecord.seq)
                    .where(FTS.c.tokens.match(expression))
                    .order_by(func.bm25(literal_column('moment_fts')), MomentRecord.seq.desc())
                    .limit(self.options.candidates)))
            semantic = []
            if vector is not None:
                distance = func.vec_distance_cosine(
                    MomentIndex.vector,
                    bindparam('vector', value = vector),
                )
                semantic = list(
                    session.scalars(
                        statement = base.where(
                            MomentIndex.vector.is_not(None),
                            MomentIndex.vector_space == self.semantic.vector_space,
                            distance <= 1 - self.options.semantic_min_similarity,
                        )
                        .order_by(distance, MomentRecord.seq.desc())
                        .limit(self.options.candidates)
                    )
                )
            fused = {}
            found = {}
            lexical_ids = {row.id for row in lexical}
            for ranking in (lexical, semantic):
                for position, row in enumerate(ranking, start = 1):
                    fused[row.id] = fused.get(row.id, 0) + 1 / (60 + position)
                    found[row.id] = row
            top = sorted(found.values(), key = lambda row: (fused[row.id], row.seq), reverse = True)
            return self._payloads(session = session, rows = top[:self.options.rerank_candidates]), lexical_ids

    async def search(
        self, *, scope: MemoryScope, request: 'SearchRequest', query: str, excluded: set[str] | None,
        task_id: str | None, validate: Callable[[Session], None] | None,
    ) -> dict:
        if not await asyncio.to_thread(self.available, scope = scope, excluded = excluded):
            return {'hits': [], 'keyword_fallback': self.semantic is None}
        vector = None
        query_error = None
        if self.semantic is not None:
            try:
                (vector,) = await self.semantic.embed(
                    texts = [query], kind = 'query', account_id = scope.account_id, task_id = task_id,
                    validate = validate,
                )
            except (CredentialFailure, RetrievalUnavailable) as error:
                query_error = str(error)
        rows, lexical = await asyncio.to_thread(
            self._candidates, scope = scope, request = request, query = query, vector = vector, excluded = excluded,
        )
        if rows and vector is not None:
            try:
                scores = await self.semantic.rerank(
                    query = query, texts = [row['text'] for row in rows], account_id = scope.account_id, task_id = task_id,
                    validate = validate,
                )
                rows = [rows[i] for i in sorted(scores, key = lambda i: (-scores[i], i))
                        if scores[i] >= self.options.rerank_min_score or rows[i]['id'] in lexical]
            except (CredentialFailure, RetrievalUnavailable) as error:
                query_error = str(error)
        hits = []
        for row in rows[:request.limit]:
            nearby = await asyncio.to_thread(
                self.expand,
                scope = scope,
                message_id = row['id'],
                before = self.options.neighbors,
                after = self.options.neighbors,
                validate = validate,
            )
            for item in nearby['records']:
                item['match'] = item['id'] == row['id']
                if item['match']:
                    item['excerpt'] = item['text']
            hits.append(nearby)
        return {'hits': hits, 'query_error': query_error, 'keyword_fallback': vector is None}

    def clear(self) -> None:
        with self.database.session(write = True) as session:
            session.execute(statement = delete(MomentIndex))
            session.execute(statement = text('DELETE FROM moment_fts'))

    def index_once(self) -> bool:
        with self.database.session(write = True) as session:
            rows = list(session.scalars(statement = select(MomentRecord)
                .outerjoin(MomentIndex, MomentIndex.seq == MomentRecord.seq)
                .where(MomentIndex.seq.is_(None)).order_by(MomentRecord.seq).limit(self.options.index_batch_size)))
            for row in rows:
                value = normalize(body(row))
                session.add(instance = MomentIndex(seq = row.seq, body = value))
                session.execute(statement = text('INSERT INTO moment_fts(rowid, tokens) VALUES (:id, :tokens)'),
                    params = {'id': row.seq, 'tokens': ' '.join(terms(value))})
            return bool(rows)

    def _unencoded(self, *, limit: int, deferred: tuple[str, ...]) -> list[tuple[int, str, str]]:
        with self.database.session() as session:
            return list(
                session.execute(
                    statement = select(MomentIndex.seq, MomentIndex.body, MomentRecord.account_id)
                    .join(MomentRecord, MomentRecord.seq == MomentIndex.seq)
                    .where(
                        or_(
                            MomentIndex.vector.is_(None),
                            MomentIndex.vector_space.is_distinct_from(self.semantic.vector_space),
                        ),
                        MomentRecord.account_id.not_in(deferred),
                    )
                    .order_by(MomentIndex.seq)
                    .limit(limit)
                )
            )

    def _batch_current(self, *, session: Session, batch: list[tuple[int, str]]) -> bool:
        keys = [seq for seq, _ in batch]
        current = dict(
            session.execute(
                statement = select(MomentIndex.seq, MomentIndex.body).where(MomentIndex.seq.in_(keys))
            ).tuples().all()
        )
        return current == dict(batch)

    def _save_vectors(self, *, batch: list[tuple[int, str]], vectors: list[bytes]) -> None:
        with self.database.session(write = True) as session:
            for (seq, text_body), vector in zip(batch, vectors, strict = True):
                row = session.get(entity = MomentIndex, ident = seq)
                if row is None or row.body != text_body:
                    continue
                row.vector = vector
                row.vector_space = self.semantic.vector_space

    async def encode_once(self) -> bool:
        if self.semantic is None:
            return False
        entries = await asyncio.to_thread(
            self._unencoded,
            limit = self.semantic.config.batch_size,
            deferred = self.encoding.deferred(),
        )
        if not entries:
            return False
        account_id = entries[0][2]
        batch = [(item[0], item[1]) for item in entries if item[2] == account_id]
        vectors = await self.encoding.encode(
            semantic = self.semantic,
            account_id = account_id,
            texts = [text_body for _, text_body in batch],
            current = lambda session: self._batch_current(session = session, batch = batch),
        )
        if vectors is not None:
            await asyncio.to_thread(self._save_vectors, batch = batch, vectors = vectors)
        return True

    async def serve(self) -> None:
        """索引进程独立于角色是否曾经浏览。"""
        while True:
            indexed = await asyncio.to_thread(self.index_once)
            encoded = await self.encode_once()
            await asyncio.sleep(delay = 0 if indexed or encoded else self.options.poll_seconds)
