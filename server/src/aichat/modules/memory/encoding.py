"""后台向量批次按账号退避。"""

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
    """延后失败账号的编码，其他账号继续建立向量。"""

    def __init__(self, *, retry_seconds: float):
        self.retry_seconds = retry_seconds
        self.retry_at: dict[str, float] = {}

    def deferred(self) -> tuple[str, ...]:
        now = time.monotonic()
        self.retry_at = {account: until for account, until in self.retry_at.items() if until > now}
        return tuple(self.retry_at)

    async def encode(
        self, *, semantic: DashScope, account_id: str, texts: list[str],
        current: Callable[[Session], bool] | None = None,
    ) -> list[bytes] | None:
        shared = account_id == SHARED_INDEX

        def validate(session: Session) -> None:
            if not current(session):
                raise IndexBatchChanged()

        try:
            vectors = await semantic.embed(
                texts = texts, kind = 'document', account_id = None if shared else account_id, task_id = None,
                validate = validate if current is not None else None,
            )
        except IndexBatchChanged:
            return None
        except (CredentialFailure, RetrievalUnavailable) as error:
            if shared:
                semantic.shared_index_failed = True
            self.retry_at[account_id] = time.monotonic() + self.retry_seconds
            logger.warning('后台向量化延后，归属 %s：%s', account_id, error)
            return None
        if shared:
            semantic.shared_index_failed = False
        return vectors
