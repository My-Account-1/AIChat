"""供应商调用授权、账本结算与计数校验。"""

import asyncio
import logging
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass
from decimal import Decimal
from typing import TypeGuard

import httpx
from sqlalchemy import update
from sqlalchemy.orm import Session

from aichat.adapters.credentials import CredentialFailure
from aichat.storage.database import Database

logger = logging.getLogger(__name__)


class ReplyScopeChanged(Exception):
    """当前回合的发言资格或记忆授权已发生变化。"""


@dataclass(frozen = True)
class ReplyCallScope:
    """每一笔角色调用绑定到授权它的具体任务。"""

    task_id: str
    check: Callable[[Session], None]
    autonomous_scene: Callable[[], str | None]


@dataclass
class CallSettlement:
    """单次供应商调用结算时写入账本的响应、用量与结果信息。"""

    usage: dict | None = None
    estimated_cost: str | Decimal | None = None
    response: dict | None = None
    error: str | None = None


_reply_scope: ContextVar[ReplyCallScope] = ContextVar('reply_scope')


def is_non_negative_int(value: object) -> TypeGuard[int]:
    """供应商计费计数只接受非负整数，排除布尔值。"""
    return type(value) is int and value >= 0


@contextmanager
def guard_requests(
    *,
    task_id: str,
    check: Callable[[Session], None],
    autonomous_scene: Callable[[], str | None],
) -> Iterator[None]:
    """同一次活动的模型、检索和媒体请求沿用发布时的授权。"""
    token = _reply_scope.set(
        ReplyCallScope(
            task_id = task_id,
            check = check,
            autonomous_scene = autonomous_scene,
        )
    )
    try:
        yield
    finally:
        _reply_scope.reset(token)


def check_reply_scope(*, session: Session) -> None:
    """后台索引和管理操作独立于聊天回合。"""
    if scope := _reply_scope.get(None):
        scope.check(session)


def admit_call(
    *,
    session: Session,
    record,
    validate: Callable[[Session], None] | None = None,
) -> None:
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


def _settle_call(
    *,
    database: Database,
    table,
    call_id: str,
    status: str,
    settlement: CallSettlement,
    error: str | None = None,
) -> None:
    with database.session(write = True) as session:
        call = session.get(entity = table, ident = call_id)
        call.status = status
        if settlement.usage is not None:
            call.usage = settlement.usage
        if settlement.estimated_cost is not None:
            call.estimated_cost = str(settlement.estimated_cost)
        if settlement.response is not None and hasattr(call, 'response'):
            call.response = settlement.response
        if hasattr(call, 'error'):
            call.error = error


@contextmanager
def track_call(
    *,
    database: Database,
    record,
    validate: Callable[[Session], None] | None = None,
) -> Iterator[CallSettlement]:
    """登记调用账本，并保证在正常返回、异常或取消路径上完成结算。"""
    table = type(record)
    call_id = record.id
    with database.session(write = True) as session:
        admit_call(session = session, record = record, validate = validate)
    settlement = CallSettlement()
    try:
        yield settlement
    except asyncio.CancelledError:
        try:
            with database.session(write = True) as session:
                session.execute(
                    statement = update(table)
                    .where(table.id == call_id, table.status == 'calling')
                    .values(status = 'uncertain'),
                )
        except Exception:
            logger.exception('取消供应商调用后未能更新调用账本 %s', call_id)
        raise
    except Exception as error:
        status = 'uncertain' if isinstance(error, httpx.TransportError) else 'failed'
        reason = (
            settlement.error
            if settlement.error is not None
            else error.reason
            if isinstance(error, CredentialFailure)
            else type(error).__name__
        )
        try:
            _settle_call(
                database = database,
                table = table,
                call_id = call_id,
                status = status,
                settlement = settlement,
                error = reason,
            )
        except Exception:
            logger.exception('供应商调用异常后未能更新调用账本 %s', call_id)
        raise
    else:
        _settle_call(
            database = database,
            table = table,
            call_id = call_id,
            status = 'completed',
            settlement = settlement,
            error = None,
        )
