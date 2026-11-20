"""在每次供应商提交前检查当前回合的授权。"""

from collections.abc import Callable
from contextvars import ContextVar

from sqlalchemy.orm import Session


class ReplyScopeChanged(Exception):
    """当前回合的发言资格或记忆授权已发生变化。"""


reply_scope: ContextVar[Callable[[Session], None] | None] = ContextVar('reply_scope', default = None)


def check_reply_scope(*, session: Session) -> None:
    """后台索引和管理操作独立于聊天回合。"""
    if check := reply_scope.get():
        check(session)
