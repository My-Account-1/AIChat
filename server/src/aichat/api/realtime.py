"""增量同步入口与短暂输入提示。"""

import asyncio
from contextlib import suppress
from typing import Annotated

from fastapi import APIRouter, Query, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount
from aichat.modules.accounts import AccountError

router = APIRouter(prefix = '/v1')


@router.get('/snapshot')
def snapshot(account_id: CurrentAccount, service: ApiServices):
    return service.sync.snapshot(account_id = account_id)


@router.get('/sync')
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
    try:
        with service.signals.subscribe(account_id = account_id) as signal:
            while True:
                signal.clear()
                await run_in_threadpool(service.accounts.device_session, session_id = device.id)
                cursor = await run_in_threadpool(service.sync.latest, account_id = account_id)
                await websocket.send_json(
                    data = {
                        'type': 'sync',
                        'cursor': cursor,
                        'typing': sorted(service.signals.typing.get(account_id, ())),
                    }
                )
                try:
                    await asyncio.wait_for(
                        fut = signal.wait(), timeout = service.settings.server.heartbeat_seconds
                    )
                except TimeoutError:
                    pass
    except AccountError:
        with suppress(WebSocketDisconnect):
            await websocket.close(code = 4401)
    except WebSocketDisconnect:
        pass
