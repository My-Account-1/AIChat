"""HTTP 与实时连接的组装入口。"""

import asyncio
import base64
from contextlib import suppress
from typing import Annotated
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from fastapi import Depends, FastAPI, HTTPException, Query, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, Field, field_validator
from starlette.concurrency import run_in_threadpool

from aichat.accounts import AccountError, Accounts
from aichat.config import Settings
from aichat.storage import Database
from aichat.sync import LiveSignals, SyncLog


class LoginRequest(BaseModel):
    """安装实例生成稳定设备标识，密码只用于本次登录。"""

    username: str = Field(min_length = 1, max_length = 64)
    password: str = Field(min_length = 1, max_length = 256)
    device_id: str = Field(min_length = 1, max_length = 128)


class ProfilePatch(BaseModel):
    """头像为压缩后的 JPEG 或 PNG，随资料离线缓存。"""

    nickname: str | None = Field(default = None, min_length = 1, max_length = 64)
    avatar: str | None = Field(default = None, max_length = 350000)
    timezone: str | None = None

    @field_validator('nickname')
    @classmethod
    def validate_nickname(cls, value: str | None) -> str:
        if value is None or not value.strip():
            raise ValueError('昵称不能为空')
        return value.strip()

    @field_validator('timezone')
    @classmethod
    def validate_timezone(cls, value: str | None) -> str:
        try:
            ZoneInfo(key = value or '')
        except (ZoneInfoNotFoundError, ValueError) as error:
            raise ValueError('时区无效') from error
        return value

    @field_validator('avatar')
    @classmethod
    def validate_avatar(cls, value: str | None) -> str | None:
        if value is not None:
            try:
                content = base64.b64decode(s = value, validate = True)
            except ValueError as error:
                raise ValueError('头像格式无效') from error
            if not content.startswith((b'\xff\xd8\xff', b'\x89PNG\r\n\x1a\n')):
                raise ValueError('请选择 JPEG 或 PNG 图片')
        return value


def create_app(*, settings: Settings | None = None) -> FastAPI:
    """为单 worker 部署组装账号、同步日志和实时通知。"""
    actual = settings or Settings.load()
    database = Database(directory = actual.server.data_dir)
    accounts = Accounts(database = database, options = actual.server)
    sync = SyncLog(database = database, page_size = actual.server.sync_page_size)
    signals = LiveSignals()
    app = FastAPI(title = 'AIChat', version = '0.1.0')
    bearer = HTTPBearer(auto_error = False)

    @app.exception_handler(AccountError)
    async def account_error(request, error: AccountError):
        return JSONResponse(status_code = error.status, content = {'detail': error.message})

    def credentials(value: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer)]) -> str:
        if value is None:
            raise HTTPException(status_code = 401, detail = '请登录')
        return value.credentials

    def current_account(token: Annotated[str, Depends(credentials)]) -> str:
        return accounts.authenticate(token = token)

    @app.get('/v1/server')
    def server_info():
        return {'server_id': database.server_id, 'protocol_version': 1, 'name': 'AIChat'}

    @app.post('/v1/auth/login')
    def login(body: LoginRequest):
        return accounts.login(**body.model_dump()) | {'server_id': database.server_id}

    @app.post('/v1/auth/logout', status_code = 204)
    async def logout(token: Annotated[str, Depends(credentials)]):
        account_id = await run_in_threadpool(accounts.authenticate, token = token)
        await run_in_threadpool(accounts.logout, token = token)
        signals.notify(account_id = account_id)

    @app.get('/v1/me')
    def me(account_id: Annotated[str, Depends(current_account)]):
        return accounts.get(account_id = account_id)

    @app.patch('/v1/me')
    async def update_me(body: ProfilePatch, account_id: Annotated[str, Depends(current_account)]):
        value = await run_in_threadpool(
            accounts.update, account_id = account_id, changes = body.model_dump(exclude_unset = True)
        )
        signals.notify(account_id = account_id)
        return value

    @app.get('/v1/catalog')
    def catalog(account_id: Annotated[str, Depends(current_account)]):
        return actual.catalog

    @app.get('/v1/sync')
    def read_events(
        account_id: Annotated[str, Depends(current_account)], after: Annotated[int, Query(ge = 0)] = 0
    ):
        return sync.read(account_id = account_id, after = after)

    @app.websocket('/v1/live')
    async def live(websocket: WebSocket):
        token = websocket.headers.get('authorization', '').removeprefix('Bearer ')
        try:
            account_id = await run_in_threadpool(accounts.authenticate, token = token)
        except AccountError:
            await websocket.close(code = 4401)
            return
        await websocket.accept()
        try:
            with signals.subscribe(account_id = account_id) as signal:
                while True:
                    signal.clear()
                    await run_in_threadpool(accounts.authenticate, token = token)
                    cursor = await run_in_threadpool(sync.latest, account_id = account_id)
                    await websocket.send_json(data = {'type': 'sync', 'cursor': cursor})
                    try:
                        await asyncio.wait_for(
                            fut = signal.wait(), timeout = actual.server.heartbeat_seconds
                        )
                    except TimeoutError:
                        pass
        except AccountError:
            with suppress(WebSocketDisconnect):
                await websocket.close(code = 4401)
        except WebSocketDisconnect:
            pass

    return app
