"""账号 HTTP 入口与资料输入校验。"""

from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from fastapi import APIRouter, Request, Response
from pydantic import BaseModel, Field, field_validator
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount, CurrentDevice
from aichat.api.session_proof import CAPABILITY, load_device_key
from aichat.config import SceneLimits
from aichat.modules.schemas import avatar_text


PROTOCOL_VERSION = 1


class LoginRequest(BaseModel):
    """安装实例生成稳定设备标识，密码只用于本次登录。"""

    username: str = Field(min_length = 1, max_length = 64)
    password: str = Field(min_length = 1, max_length = 256)
    device_id: str = Field(min_length = 1, max_length = 128)
    public_key: str = Field(min_length = 1, max_length = 256)
    server_id: str = Field(max_length = 36)
    instance: str = Field(max_length = 36)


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
        return avatar_text(value)


router = APIRouter(prefix = '/v1')


@router.get('/server')
def server_info(request: Request, response: Response, service: ApiServices):
    response.headers['Cache-Control'] = 'no-store'
    return {
        'server_id': service.proof.server_id,
        'instance': service.proof.instance,
        'protocol_version': PROTOCOL_VERSION,
        'capabilities': [CAPABILITY],
        'server_version': request.app.version,
        'name': 'AIChat',
    }


@router.post('/auth/login')
def login(body: LoginRequest, service: ApiServices):
    service.proof.check_target(server_id = body.server_id, instance = body.instance)
    load_device_key(encoded = body.public_key)
    return service.accounts.login(
        **body.model_dump(exclude = {'server_id', 'instance'}),
    ) | {'server_id': service.proof.server_id}


@router.post('/auth/logout', status_code = 204)
async def logout(device: CurrentDevice, service: ApiServices):
    await run_in_threadpool(service.accounts.logout, session_id = device.id)
    service.signals.notify(account_id = device.account_id)


@router.get('/me')
def me(account_id: CurrentAccount, service: ApiServices):
    return service.accounts.get(account_id = account_id)


@router.patch('/me')
async def update_me(body: ProfilePatch, account_id: CurrentAccount, service: ApiServices):
    def project(*, session, account_id):
        contacts = service.contacts.profile_changed(session = session, account_id = account_id)
        groups = service.shared_groups.profile_changed(session = session, account_id = account_id)
        return list(set(contacts + groups))

    value, peers = await run_in_threadpool(
        service.accounts.update,
        account_id = account_id,
        changes = body.model_dump(exclude_unset = True),
        project_contacts = project,
    )
    for recipient in (account_id, *peers):
        service.signals.notify(account_id = recipient)
    return value


@router.get('/catalog')
def catalog(account_id: CurrentAccount, service: ApiServices):
    return service.characters.catalog(account_id = account_id)


@router.get('/activity-limits')
def activity_limits(account_id: CurrentAccount, service: ApiServices):
    return service.billing.get(account_id = account_id)


@router.put('/activity-limits')
async def save_activity_limits(body: SceneLimits, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(service.billing.save, account_id = account_id, limits = body)
    service.signals.notify(account_id = account_id)
    return value
