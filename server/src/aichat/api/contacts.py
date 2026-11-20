"""真人账号查找与好友关系入口。"""

from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Query
from pydantic import BaseModel, Field
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount
from aichat.modules.contacts import ContactAction


class NewRequest(BaseModel):
    """每次新的好友申请持有客户端生成的稳定标识。"""

    id: UUID
    peer_id: UUID


class ContactChange(BaseModel):
    """关系代次标识使延迟提交只作用于原先看到的好友关系。"""

    action: ContactAction
    friendship_id: UUID
    remark: str = Field(default = '', max_length = 64)


router = APIRouter(prefix = '/v1/contacts')


@router.get('/lookup')
def lookup(
    username: Annotated[str, Query(min_length = 1, max_length = 64)],
    account_id: CurrentAccount, service: ApiServices,
):
    return service.contacts.lookup(account_id = account_id, username = username)


@router.post('/requests')
async def request(body: NewRequest, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.contacts.request,
        account_id = account_id, peer_id = str(body.peer_id), request_id = str(body.id),
    )
    for recipient in (account_id, value['id']):
        service.signals.notify(account_id = recipient)
    return value


@router.post('/requests/{request_id}/accept')
async def accept(request_id: UUID, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.contacts.accept, account_id = account_id, request_id = str(request_id),
    )
    for recipient in (account_id, value['id']):
        service.signals.notify(account_id = recipient)
    return value


@router.patch('/{peer_id}')
async def change(peer_id: UUID, body: ContactChange, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.contacts.change,
        account_id = account_id, peer_id = str(peer_id), action = body.action,
        friendship_id = str(body.friendship_id), remark = body.remark.strip(),
    )
    service.signals.notify(account_id = account_id)
    if body.action != 'remark':
        service.signals.notify(account_id = str(peer_id))
    return value
