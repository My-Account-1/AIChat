"""在登记供应商调用时核对当前业务授权。"""

from collections.abc import Callable, Iterator
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass

from sqlalchemy.orm import Session


class ReplyScopeChanged(Exception):
    """当前回合的发言资格或记忆授权已发生变化。"""


@dataclass(frozen = True)
class ReplyCallScope:
    """每一笔角色调用绑定到授权它的具体任务。"""

    task_id: str
    check: Callable[[Session], None]
    autonomous_scene: Callable[[], str | None]


_reply_scope: ContextVar[ReplyCallScope] = ContextVar('reply_scope')


@contextmanager
def guard_requests(
    *, task_id: str, check: Callable[[Session], None], autonomous_scene: Callable[[], str | None],
) -> Iterator[None]:
    """同一次活动的模型、检索和媒体请求沿用发布时的授权。"""
    token = _reply_scope.set(ReplyCallScope(task_id = task_id, check = check, autonomous_scene = autonomous_scene))
    try:
        yield
    finally:
        _reply_scope.reset(token)


def check_reply_scope(*, session: Session) -> None:
    """后台索引和管理操作独立于聊天回合。"""
    if scope := _reply_scope.get(None):
        scope.check(session)


def admit_call(*, session: Session, record, validate: Callable[[Session], None] | None = None) -> None:
    """提交调用记录的事务授予派发许可，结果写回时重新核对授权。"""
    if validate is not None:
        validate(session)
    if record.task_id is not None:
        scope = _reply_scope.get()
        if scope.task_id != record.task_id:
            raise ReplyScopeChanged()
        scope.check(session)
        record.autonomous_scene = scope.autonomous_scene()
    session.add(instance = record)
