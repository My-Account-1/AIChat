"""聊天和朋友圈共用的候选排序与重排。"""

from collections.abc import Callable

from sqlalchemy.orm import Session

from aichat.adapters.credentials import CredentialFailure
from aichat.adapters.dashscope import DashScope, RetrievalUnavailable

_RANK_OFFSET = 40


def select_candidates(
    *,
    keyword_order: list[int],
    vector_order: list[int],
    keyword_matches: set[int],
    complete_vectors: set[int],
    latest_sequence: Callable[[int], int],
    limit: int,
) -> tuple[list[int], set[int], list[int]]:
    """融合两路名次，分别截取可重排的候选和可直接使用的候选。"""
    fused: dict[int, float] = {}
    for order in (keyword_order, vector_order):
        for rank, key in enumerate(order, start = 1):
            fused[key] = fused.get(key, 0) + 1 / (_RANK_OFFSET + rank)

    ordered = sorted(fused, key = lambda key: (-fused[key], -latest_sequence(key), key))
    rerank = ordered[:limit]
    keyword_positions = {index for index, key in enumerate(rerank) if key in keyword_matches}
    local = [key for key in ordered if key in keyword_matches or key in complete_vectors][:limit]
    return rerank, keyword_positions, local


async def rerank_order(
    *,
    semantic: DashScope | None,
    query: str,
    texts: list[str],
    keyword_positions: set[int],
    min_score: float,
    account_id: str,
    task_id: str | None,
    validate: Callable[[Session], None] | None,
) -> tuple[list[int] | None, str | None]:
    """返回重排位置和错误；缺少重排结果时沿用本地排序。"""
    if semantic is None or not texts:
        return None, None
    try:
        scores = await semantic.rerank(
            query = query,
            texts = texts,
            account_id = account_id,
            task_id = task_id,
            validate = validate,
        )
    except (CredentialFailure, RetrievalUnavailable) as error:
        return None, str(error)
    return [
        position
        for position in sorted(scores, key = lambda index: (-scores[index], index))
        if scores[position] >= min_score or position in keyword_positions
    ], None
