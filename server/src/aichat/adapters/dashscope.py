"""DashScope 文本编码和候选重排协议。"""

import os
from math import isfinite

import httpx
from sqlite_vec import serialize_float32

from aichat.config import SemanticSearch


class RetrievalUnavailable(Exception):
    """外部语义服务当前不可用，调用方可继续使用本地检索。"""


class DashScope:
    """只收发用于检索的正文、查询和候选位置。"""

    def __init__(self, *, config: SemanticSearch, client: httpx.AsyncClient) -> None:
        self.config = config
        self.client = client

    async def _request(self, *, route: str, body: dict) -> dict:
        key = os.getenv(self.config.api_key_env)
        if not key:
            raise RetrievalUnavailable('未配置语义服务凭据')
        try:
            response = await self.client.post(
                url = f'{self.config.base_url.rstrip("/")}/{route}',
                json = body,
                headers = {'Authorization': f'Bearer {key}'},
                timeout = self.config.timeout_seconds,
            )
            response.raise_for_status()
            return response.json()['output']
        except (httpx.HTTPError, ValueError, KeyError) as error:
            raise RetrievalUnavailable('语义服务请求失败') from error

    async def embed(self, *, texts: list[str], kind: str) -> list[bytes]:
        """分别使用 document 与 query 编码，按输入位置归还向量。"""
        output = await self._request(
            route = 'embeddings/text-embedding/text-embedding',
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

    async def rerank(self, *, query: str, texts: list[str]) -> dict[int, float]:
        """返回候选位置与相关性，调用方负责恢复实际来源。"""
        output = await self._request(
            route = 'rerank/text-rerank/text-rerank',
            body = {
                'model': self.config.rerank_model,
                'input': {'query': query, 'documents': texts},
                'parameters': {'top_n': len(texts)},
            },
        )
        try:
            scores = {row['index']: float(row['relevance_score']) for row in output['results']}
            if scores.keys() != set(range(len(texts))) or not all(map(isfinite, scores.values())):
                raise ValueError('重排位置未对应原候选')
            return scores
        except (KeyError, TypeError, ValueError) as error:
            raise RetrievalUnavailable('语义服务返回无效重排结果') from error
