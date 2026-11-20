"""角色与预设管理入口。"""

from typing import Literal
from uuid import UUID

from fastapi import APIRouter
from pydantic import BaseModel
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount
from aichat.modules.schemas import RoleConfig, RoleWrite


class NewRole(RoleWrite):
    """交互式创建携带稳定标识供重试。"""

    id: UUID | None = None


class NewPreset(RoleConfig):
    """预设创建标识独立于卡片配置。"""

    id: UUID | None = None


class ContactState(BaseModel):
    """普通联系开关与注销分开操作。"""

    state: Literal['active', 'inactive']


class ModelDefaults(BaseModel):
    """账号选项只预填后续新角色。"""

    prepare_model: str
    reply_model: str


class RevokeRequest(BaseModel):
    """确认令牌由服务器签发并等待规定时长。"""

    confirmation_id: str


router = APIRouter(prefix = '/v1')


@router.get('/defaults')
def defaults(account_id: CurrentAccount, service: ApiServices):
    return service.characters.defaults(account_id = account_id)


@router.put('/defaults')
async def update_defaults(body: ModelDefaults, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.characters.save_defaults, account_id = account_id, **body.model_dump()
    )
    service.signals.notify(account_id = account_id)
    return value


@router.get('/roles')
def roles(account_id: CurrentAccount, service: ApiServices):
    return {'roles': service.characters.list_roles(account_id = account_id)}


@router.post('/roles', status_code = 201)
async def create_role(body: NewRole, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.characters.create,
        account_id = account_id,
        value = body,
        role_id = str(body.id) if body.id else None,
    )
    service.signals.notify(account_id = account_id)
    return value


@router.get('/roles/{role_id}')
def role(role_id: str, account_id: CurrentAccount, service: ApiServices):
    return service.characters.get(account_id = account_id, role_id = role_id)


@router.put('/roles/{role_id}')
async def update_role(
    role_id: str, body: RoleWrite, account_id: CurrentAccount, service: ApiServices
):
    value = await run_in_threadpool(
        service.characters.update, account_id = account_id, role_id = role_id, value = body
    )
    recipients = await run_in_threadpool(service.shared_groups.role_recipients, role_id = role_id)
    for recipient in recipients | {account_id}:
        service.signals.notify(account_id = recipient)
    return value


@router.put('/roles/{role_id}/contact')
async def set_contact(
    role_id: str, body: ContactState, account_id: CurrentAccount, service: ApiServices
):
    value = await run_in_threadpool(
        service.characters.set_state, account_id = account_id, role_id = role_id, state = body.state
    )
    if body.state != 'active':
        service.signals.set_typing(
            account_id = account_id, conversation_id = value['conversation_id'], active = False
        )
    service.signals.notify(account_id = account_id)
    return value


@router.post('/roles/{role_id}/revocation-confirmation')
def confirm_revocation(role_id: str, account_id: CurrentAccount, service: ApiServices):
    return service.characters.request_revocation(account_id = account_id, role_id = role_id)


@router.post('/roles/{role_id}/revoke')
async def revoke(
    role_id: str, body: RevokeRequest, account_id: CurrentAccount, service: ApiServices
):
    value = await run_in_threadpool(
        service.characters.set_state,
        account_id = account_id,
        role_id = role_id,
        state = 'revoked',
        confirmation_id = body.confirmation_id,
    )
    service.signals.set_typing(
        account_id = account_id, conversation_id = value['conversation_id'], active = False
    )
    recipients = await run_in_threadpool(service.shared_groups.role_recipients, role_id = role_id)
    for recipient in recipients:
        service.signals.notify(account_id = recipient)
    return value


@router.get('/presets')
def presets(account_id: CurrentAccount, service: ApiServices):
    return {'presets': service.characters.presets(account_id = account_id)}


@router.post('/presets', status_code = 201)
async def create_preset(body: NewPreset, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.characters.save_preset,
        account_id = account_id,
        config = RoleConfig.model_validate(body.model_dump(exclude = {'id'})),
        create_id = str(body.id) if body.id else None,
    )
    service.signals.notify(account_id = account_id)
    return value


@router.put('/presets/{preset_id}')
async def update_preset(
    preset_id: str, body: RoleConfig, account_id: CurrentAccount, service: ApiServices
):
    value = await run_in_threadpool(
        service.characters.save_preset, account_id = account_id, config = body, preset_id = preset_id
    )
    service.signals.notify(account_id = account_id)
    return value


@router.delete('/presets/{preset_id}', status_code = 204)
async def delete_preset(preset_id: str, account_id: CurrentAccount, service: ApiServices):
    await run_in_threadpool(
        service.characters.delete_preset, account_id = account_id, preset_id = preset_id
    )
    service.signals.notify(account_id = account_id)
