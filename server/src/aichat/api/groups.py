"""群创建、成员管理和群生命周期。"""

from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter
from pydantic import BaseModel, ConfigDict, Field, StringConstraints
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount

Title = Annotated[str, StringConstraints(strip_whitespace = True, min_length = 1, max_length = 64)]
Nickname = Annotated[str, StringConstraints(strip_whitespace = True, max_length = 64)]


class NewGroup(BaseModel):
    """群名和本账号的初始角色列表。"""

    id: UUID | None = None
    title: Title
    role_ids: set[UUID] = Field(min_length = 1, max_length = 100)


class GroupChanges(BaseModel):
    """分别修改群名称和用户在本群中的昵称。"""

    title: Title | None = None
    user_nickname: Nickname | None = None
    allow_autonomy: bool | None = None


class MemberChanges(BaseModel):
    """以稳定角色 ID 表示本次加入和移除的角色。"""

    model_config = ConfigDict(extra = 'forbid')

    add_role_ids: set[UUID] = Field(max_length = 100)
    remove_role_ids: set[UUID] = Field(max_length = 100)


class GroupNickname(BaseModel):
    """空字符串恢复原昵称。"""

    nickname: Nickname


class StateChange(BaseModel):
    """停用可恢复，解散使用独立确认。"""

    state: Literal['active', 'inactive']


class Dissolve(BaseModel):
    """确认令牌由同一群的服务器操作签发。"""

    confirmation_id: UUID


router = APIRouter(prefix = '/v1/groups')


async def modify(service, account_id, handler, **values):
    result = await run_in_threadpool(handler, account_id = account_id, **values)
    return result


@router.post('', status_code = 201)
async def create(body: NewGroup, account_id: CurrentAccount, service: ApiServices):
    return await modify(
        service,
        account_id,
        service.groups.create,
        group_id = str(body.id) if body.id else None,
        title = body.title,
        role_ids = set(map(str, body.role_ids)),
    )


@router.get('/{group_id}')
def get(group_id: str, account_id: CurrentAccount, service: ApiServices):
    return service.groups.get(account_id = account_id, group_id = group_id)


@router.patch('/{group_id}')
async def update(
    group_id: str, body: GroupChanges, account_id: CurrentAccount, service: ApiServices
):
    return await modify(
        service, account_id, service.groups.update, group_id = group_id, **body.model_dump()
    )


@router.put('/{group_id}/members')
async def members(
    group_id: str, body: MemberChanges, account_id: CurrentAccount, service: ApiServices
):
    return await modify(
        service,
        account_id,
        service.groups.update_members,
        group_id = group_id,
        add_role_ids = set(map(str, body.add_role_ids)),
        remove_role_ids = set(map(str, body.remove_role_ids)),
    )


@router.put('/{group_id}/members/{role_id}/nickname')
async def nickname(
    group_id: str,
    role_id: str,
    body: GroupNickname,
    account_id: CurrentAccount,
    service: ApiServices,
):
    return await modify(
        service,
        account_id,
        service.groups.nickname,
        group_id = group_id,
        role_id = role_id,
        nickname = body.nickname,
    )


@router.put('/{group_id}/state')
async def state(group_id: str, body: StateChange, account_id: CurrentAccount, service: ApiServices):
    return await modify(
        service, account_id, service.groups.state, group_id = group_id, state = body.state
    )


@router.post('/{group_id}/dissolution-confirmation')
def confirmation(group_id: str, account_id: CurrentAccount, service: ApiServices):
    return service.groups.confirmation(account_id = account_id, group_id = group_id)


@router.post('/{group_id}/dissolve')
async def dissolve(group_id: str, body: Dissolve, account_id: CurrentAccount, service: ApiServices):
    return await modify(
        service,
        account_id,
        service.groups.state,
        group_id = group_id,
        state = 'dissolved',
        confirmation_id = str(body.confirmation_id),
    )
