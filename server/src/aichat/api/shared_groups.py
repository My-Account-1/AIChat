"""真人共享群的通信入口。"""

from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, Path
from pydantic import BaseModel, Field
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount
from aichat.api.groups import Dissolve, Nickname, Title


class NewSharedGroup(BaseModel):
    """创建请求使用客户端生成的群 ID。"""

    id: UUID
    title: Title
    friend_ids: set[UUID] = Field(default_factory = set, max_length = 100)


class Invitation(BaseModel):
    """邀请回执关联一批好友。"""

    id: UUID
    friend_ids: set[UUID] = Field(min_length = 1, max_length = 100)


class GroupEdit(BaseModel):
    """群名由群主管理，群昵称由成员管理。"""

    membership_id: UUID
    title: Title | None = None
    nickname: Nickname | None = None


class ManageMember(BaseModel):
    """成员操作由客户端当前看到的成员代次发起。"""

    action: Literal['leave', 'remove', 'transfer']
    target_id: UUID
    membership_id: UUID


router = APIRouter(prefix = '/v1/shared-groups')


async def modify(service: ApiServices, handler, **values):
    result, recipients = await run_in_threadpool(handler, **values)
    for account_id in recipients:
        service.signals.notify(account_id = account_id)
    return result


@router.post('', status_code = 201)
async def create(body: NewSharedGroup, account_id: CurrentAccount, service: ApiServices):
    return await modify(
        service, service.shared_groups.create, account_id = account_id,
        group_id = str(body.id), title = body.title, friend_ids = set(map(str, body.friend_ids)),
    )


@router.get('/{group_id}')
def get(group_id: UUID, account_id: CurrentAccount, service: ApiServices):
    return service.shared_groups.get(account_id = account_id, group_id = str(group_id))


@router.get('/{group_id}/avatars/{avatar_id}')
def avatar(
    group_id: UUID, avatar_id: Annotated[str, Path(pattern = r'^[0-9a-f]{64}$')],
    account_id: CurrentAccount, service: ApiServices,
):
    return service.shared_groups.avatar(account_id = account_id, group_id = str(group_id), avatar_id = avatar_id)


@router.post('/{group_id}/invitations')
async def invite(group_id: UUID, body: Invitation, account_id: CurrentAccount, service: ApiServices):
    return await modify(
        service, service.shared_groups.invite, account_id = account_id, group_id = str(group_id),
        invitation_id = str(body.id), friend_ids = set(map(str, body.friend_ids)),
    )


@router.patch('/{group_id}')
async def edit(group_id: UUID, body: GroupEdit, account_id: CurrentAccount, service: ApiServices):
    return await modify(
        service, service.shared_groups.edit, account_id = account_id, group_id = str(group_id),
        membership_id = str(body.membership_id), title = body.title, nickname = body.nickname,
    )


@router.post('/{group_id}/members/actions')
async def manage(group_id: UUID, body: ManageMember, account_id: CurrentAccount, service: ApiServices):
    return await modify(
        service, service.shared_groups.manage, account_id = account_id, group_id = str(group_id),
        action = body.action, target_id = str(body.target_id), membership_id = str(body.membership_id),
    )


@router.post('/{group_id}/dissolution-confirmation')
def confirmation(group_id: UUID, account_id: CurrentAccount, service: ApiServices):
    return service.shared_groups.confirmation(account_id = account_id, group_id = str(group_id))


@router.post('/{group_id}/dissolve')
async def dissolve(group_id: UUID, body: Dissolve, account_id: CurrentAccount, service: ApiServices):
    return await modify(
        service, service.shared_groups.dissolve, account_id = account_id, group_id = str(group_id),
        confirmation_id = str(body.confirmation_id),
    )
