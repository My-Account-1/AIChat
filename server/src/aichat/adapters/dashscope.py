"""DashScope 文本编码和候选重排协议。"""

from collections.abc import Callable
from datetime import UTC, datetime
from decimal import Decimal
from math import isfinite
from uuid import uuid4

import httpx
from sqlite_vec import serialize_float32
from sqlalchemy.orm import Session

from aichat.adapters.credentials import Credentials, check_response
from aichat.adapters.request_scope import is_non_negative_int, track_call
from aichat.config import SemanticSearch
from aichat.storage.activity import RetrievalCall
from aichat.storage.database import Database


class RetrievalUnavailable(Exception):
    """外部语义服务当前不可用，调用方可继续使用本地检索。"""


class DashScope:
    """只收发用于检索的正文、查询和候选位置。"""

    def __init__(
        self,
        *,
        config: SemanticSearch,
        client: httpx.AsyncClient,
        database: Database,
        credentials: Credentials,
    ) -> None:
        self.config = config
        self.client = client
        self.database = database
        self.credentials = credentials
        self.shared_index_failed = False

    @property
    def vector_space(self) -> str:
        """同一编码空间由地址、模型及返回维度共同确定。"""
        return f'{self.config.base_url}:{self.config.embedding_model}:{self.config.dimension}'

    async def _request[T](
        self,
        *,
        route: str,
        body: dict,
        account_id: str | None,
        task_id: str | None,
        operation: str,
        unit_price: Decimal,
        decode: Callable[[dict], T],
        validate: Callable[[Session], None] | None = None,
    ) -> T:
        key = (
            self.credentials.shared_index()
            if account_id is None
            else self.credentials.bind(account_id = account_id, group = self.config.api_key_env)
        )
        record = RetrievalCall(
            id = str(uuid4()),
            account_id = account_id,
            task_id = task_id,
            operation = operation,
            model_id = body['model'],
            price = {
                'currency': 'CNY',
                'version': self.config.price_version,
                'per_million_tokens': str(unit_price),
                'credential': key.attribution(),
            },
            status = 'calling',
            created_at = datetime.now(tz = UTC).isoformat(),
        )
        try:
            with track_call(database = self.database, record = record, validate = validate) as settlement:
                response = await self.client.post(
                    url = f'{self.config.base_url.rstrip("/")}/{route}',
                    json = body,
                    headers = key.headers(),
                    timeout = self.config.timeout_seconds,
                )
                await check_response(response = response)
                payload = response.json()
                if isinstance(payload, dict) and isinstance(payload.get('usage'), dict):
                    settlement.usage = payload['usage']
                    tokens = payload['usage'].get('total_tokens')
                    if is_non_negative_int(tokens):
                        settlement.estimated_cost = Decimal(tokens) * unit_price / 1000000
                if not isinstance(payload, dict) or not isinstance(payload.get('output'), dict):
                    raise ValueError('语义响应缺少输出对象')
                return decode(payload['output'])
        except (httpx.HTTPError, ValueError) as error:
            raise RetrievalUnavailable('语义服务请求失败') from error

    async def embed(
        self, *, texts: list[str], kind: str, account_id: str | None, task_id: str | None,
        validate: Callable[[Session], None] | None = None,
    ) -> list[bytes]:
        """分别使用 document 与 query 编码，按输入位置归还向量。"""
        def decode(output: dict) -> list[bytes]:
            try:
                rows = {item['text_index']: item['embedding'] for item in output['embeddings']}
                vectors = [rows[index] for index in range(len(texts))]
                if any(
                    len(vector) != self.config.dimension
                    or not all(map(isfinite, vector))
                    or not any(vector)
                    for vector in vectors
                ):
                    raise ValueError('向量维度或内容无效')
                return [serialize_float32(vector) for vector in vectors]
            except (KeyError, TypeError, ValueError, OverflowError) as error:
                raise RetrievalUnavailable('语义服务返回无效向量') from error

        return await self._request(
            route = 'embeddings/text-embedding/text-embedding',
            decode = decode,
            account_id = account_id, task_id = task_id,
            operation = 'shared_index' if account_id is None else 'embedding_' + kind,
            unit_price = self.config.embedding_per_million,
            validate = validate,
            body = {
                'model': self.config.embedding_model,
                'input': {'texts': texts},
                'parameters': {
                    'dimension': self.config.dimension,
                    'text_type': kind,
                    'output_type': 'dense',
                },
            },
        )

    async def rerank(
        self, *, query: str, texts: list[str], account_id: str, task_id: str | None,
        validate: Callable[[Session], None] | None = None,
    ) -> dict[int, float]:
        """返回候选位置与相关性，调用方负责恢复实际来源。"""
        def decode(output: dict) -> dict[int, float]:
            try:
                scores = {row['index']: float(row['relevance_score']) for row in output['results']}
                if scores.keys() != set(range(len(texts))) or not all(map(isfinite, scores.values())):
                    raise ValueError('重排位置未对应原候选')
                return scores
            except (KeyError, TypeError, ValueError) as error:
                raise RetrievalUnavailable('语义服务返回无效重排结果') from error

        return await self._request(
            route = 'rerank/text-rerank/text-rerank',
            decode = decode,
            account_id = account_id, task_id = task_id,
            operation = 'rerank', unit_price = self.config.rerank_per_million,
            validate = validate,
            body = {
                'model': self.config.rerank_model,
                'input': {'query': query, 'documents': texts},
                'parameters': {'top_n': len(texts)},
            },
        )
