"""增量同步入口与短暂输入提示。"""

import asyncio
from contextlib import suppress
from typing import Annotated, Literal

from anyio import CancelScope
from fastapi import APIRouter, Query, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse
from pydantic import BaseModel, JsonValue
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount
from aichat.contract import SyncKind
from aichat.modules.accounts import AccountError

class SyncEventView(BaseModel):
    """单个同步实体包含稳定 ID、位置与当前业务载荷。"""

    seq: int
    id: str
    account_id: str
    kind: SyncKind
    entity_id: str
    payload: dict[str, JsonValue]
    created_at: str


class RecoveredMessage(BaseModel):
    """快照恢复的通知锚点采用正式消息字段。"""

    id: str
    seq: int
    conversation_id: str
    sender_id: str
    sender_kind: str
    sender_name: str
    kind: str
    text: str
    created_at: str
    reference_id: str | None
    reference_preview: dict[str, JsonValue] | None
    mentioned_ids: list[str]
    nudge_target_id: str | None
    asset: dict[str, JsonValue] | None


class BaseSettingsView(BaseModel):
    """快照使用零版本设置填补尚未配置的账号选项。"""
    defaults: dict[str, JsonValue]
    activity_limits: dict[str, JsonValue]


class SyncPageView(BaseModel):
    """账号同步页与快照使用同一游标契约。"""

    events: list[SyncEventView]
    cursor: int
    has_more: bool
    recent_unread: list[RecoveredMessage] = []
    base_settings: BaseSettingsView | None = None
    character_avatars: dict[str, str]


class LiveNotice(BaseModel):
    """实时通道提供短暂状态与同步提示。"""

    type: Literal['sync'] = 'sync'
    cursor: int
    typing: list[str]


router = APIRouter(prefix = '/v1')


@router.get('/snapshot', response_model = SyncPageView)
def snapshot(account_id: CurrentAccount, service: ApiServices, recover_unread: bool = False):
    page = service.sync.snapshot(account_id = account_id, recover_unread = recover_unread)
    return page | {
        'base_settings': {
            'defaults': service.characters.base_defaults(account_id = account_id),
            'activity_limits': service.billing.base_limits(account_id = account_id),
        },
    }


@router.get('/sync', response_model = SyncPageView)
def read_events(
    account_id: CurrentAccount, service: ApiServices, after: Annotated[int, Query(ge = 0)] = 0
):
    return service.sync.read(account_id = account_id, after = after)


@router.websocket('/live')
async def live(websocket: WebSocket):
    service = websocket.app.state.services
    try:
        device = await run_in_threadpool(service.proof.authenticate, connection = websocket)
    except AccountError as error:
        await websocket.send_denial_response(
            JSONResponse(
                status_code = error.status,
                content = {'detail': error.message, 'code': error.code},
            )
        )
        return
    account_id = device.account_id
    await websocket.accept()

    async def drain() -> None:
        try:
            while True:
                message = await websocket.receive()
                if message['type'] == 'websocket.disconnect':
                    return
        except WebSocketDisconnect:
            return

    async def push() -> None:
        with service.signals.subscribe(account_id = account_id) as signal:
            while True:
                signal.clear()
                await run_in_threadpool(service.accounts.device_session, session_id = device.id)
                cursor = await run_in_threadpool(service.sync.latest, account_id = account_id)
                await websocket.send_json(
                    data = LiveNotice(
                        cursor = cursor,
                        typing = sorted(service.signals.typing.get(account_id, ())),
                    ).model_dump(mode = 'json'),
                )
                try:
                    await asyncio.wait_for(
                        fut = signal.wait(), timeout = service.settings.server.heartbeat_seconds
                    )
                except TimeoutError:
                    pass

    reader = asyncio.create_task(coro = drain())
    writer = asyncio.create_task(coro = push())
    try:
        done, _ = await asyncio.wait(
            fs = (reader, writer),
            return_when = asyncio.FIRST_COMPLETED,
        )
    finally:
        for task in (reader, writer):
            if not task.done():
                task.cancel()
        # 让已取消的读写任务完成退订，再处理连接的外层取消。
        with CancelScope(shield = True):
            await asyncio.gather(reader, writer, return_exceptions = True)
    if writer in done and not writer.cancelled():
        error = writer.exception()
        if isinstance(error, AccountError):
            if reader not in done:
                with suppress(WebSocketDisconnect):
                    await websocket.close(code = 4401)
        elif error is not None and not isinstance(error, WebSocketDisconnect):
            raise error
    if reader in done and not reader.cancelled():
        error = reader.exception()
        if error is not None:
            raise error
