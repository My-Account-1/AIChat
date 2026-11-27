"""聊天与朋友圈共用的后台向量批次流程。"""

import asyncio
import logging
import time
from collections.abc import Callable

from sqlalchemy.orm import Session

from aichat.adapters.credentials import CredentialFailure
from aichat.adapters.dashscope import DashScope, RetrievalUnavailable

logger = logging.getLogger(__name__)
SHARED_INDEX = 'shared_index'


class IndexBatchChanged(Exception):
    """索引待派发批次已被替换。"""


class IndexEncoding:
    """按费用归属编码待处理记录，延后失败账号的后续批次。"""

    def __init__(self, *, semantic: DashScope | None, retry_seconds: float):
        self.semantic = semantic
        self.retry_seconds = retry_seconds
        self.retry_at: dict[str, float] = {}

    def _deferred(self) -> tuple[str, ...]:
        now = time.monotonic()
        self.retry_at = {account: until for account, until in self.retry_at.items() if until > now}
        return tuple(self.retry_at)

    async def encode_once(
        self,
        *,
        load: Callable[..., list[tuple[int, str, str]]],
        current: Callable[..., bool],
        save: Callable[..., None],
    ) -> bool:
        """选取最早待处理记录的同归属批次，在派发前确认来源仍有效。"""
        semantic = self.semantic
        if semantic is None:
            return False
        entries = await asyncio.to_thread(load, limit = semantic.config.batch_size, deferred = self._deferred())
        if not entries:
            return False
        account_id = entries[0][2]
        batch = [(key, body) for key, body, payer in entries if payer == account_id]
        shared = account_id == SHARED_INDEX

        def validate(session: Session) -> None:
            if not current(session = session, batch = batch):
                raise IndexBatchChanged()

        try:
            vectors = await semantic.embed(
                texts = [body for _, body in batch],
                kind = 'document',
                account_id = None if shared else account_id,
                task_id = None,
                validate = validate,
            )
        except IndexBatchChanged:
            return True
        except (CredentialFailure, RetrievalUnavailable) as error:
            if shared:
                semantic.shared_index_failed = True
            self.retry_at[account_id] = time.monotonic() + self.retry_seconds
            logger.warning('后台向量化延后，归属 %s：%s', account_id, error)
            return True
        if shared:
            semantic.shared_index_failed = False
        await asyncio.to_thread(save, batch = batch, vectors = vectors)
        return True
