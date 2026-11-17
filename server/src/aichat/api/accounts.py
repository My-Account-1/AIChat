"""账号 HTTP 入口与资料输入校验。"""

import base64
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from fastapi import APIRouter
from pydantic import BaseModel, Field, field_validator
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, BearerToken, CurrentAccount


class LoginRequest(BaseModel):
    """安装实例生成稳定设备标识，密码只用于本次登录。"""

    username: str = Field(min_length = 1, max_length = 64)
    password: str = Field(min_length = 1, max_length = 256)
    device_id: str = Field(min_length = 1, max_length = 128)


class ProfilePatch(BaseModel):
    """头像为压缩 JPEG 或 PNG，随资料离线缓存。"""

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


router = APIRouter(prefix = '/v1')


@router.get('/server')
def server_info(service: ApiServices):
    return {'server_id': service.server_id, 'protocol_version': 2, 'name': 'AIChat'}


@router.post('/auth/login')
def login(body: LoginRequest, service: ApiServices):
    return service.accounts.login(**body.model_dump()) | {'server_id': service.server_id}


@router.post('/auth/logout', status_code = 204)
async def logout(token: BearerToken, service: ApiServices):
    account_id = await run_in_threadpool(service.accounts.authenticate, token = token)
    await run_in_threadpool(service.accounts.logout, token = token)
    service.signals.notify(account_id = account_id)


@router.get('/me')
def me(account_id: CurrentAccount, service: ApiServices):
    return service.accounts.get(account_id = account_id)


@router.patch('/me')
async def update_me(body: ProfilePatch, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.accounts.update, account_id = account_id, changes = body.model_dump(exclude_unset = True)
    )
    service.signals.notify(account_id = account_id)
    return value


@router.get('/catalog')
def catalog(account_id: CurrentAccount, service: ApiServices):
    return service.settings.catalog
