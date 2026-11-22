"""在每次供应商提交前检查当前回合的授权。"""

from collections.abc import Callable, Iterator
from contextlib import contextmanager
from contextvars import ContextVar

from sqlalchemy.orm import Session


class ReplyScopeChanged(Exception):
    """当前回合的发言资格或记忆授权已发生变化。"""


_reply_scope: ContextVar[Callable[[Session], None] | None] = ContextVar('reply_scope', default = None)


@contextmanager
def guard_requests(check: Callable[[Session], None]) -> Iterator[None]:
    """同一次活动的模型、检索和媒体请求沿用发布时的授权。"""
    token = _reply_scope.set(check)
    try:
        yield
    finally:
        _reply_scope.reset(token)


def check_reply_scope(*, session: Session) -> None:
    """后台索引和管理操作独立于聊天回合。"""
    if check := _reply_scope.get():
        check(session)


def admit_call(*, session: Session, record) -> None:
    """提交调用记录的事务授予派发许可，结果写回时重新核对授权。"""
    check_reply_scope(session = session)
    session.add(instance = record)
