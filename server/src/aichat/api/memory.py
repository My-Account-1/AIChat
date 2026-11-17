"""角色记忆查看、搜索与来源展开。"""

from typing import Annotated

from fastapi import APIRouter, Query

from aichat.api.dependencies import ApiServices, CurrentAccount
from aichat.modules.memory.search import MemoryScope, SearchRequest

router = APIRouter(prefix = '/v1/roles/{role_id}/memory')


@router.get('')
def browse(
    role_id: str,
    account_id: CurrentAccount,
    service: ApiServices,
    before: Annotated[int | None, Query(ge = 1)] = None,
    conversation_id: Annotated[str | None, Query(max_length = 64)] = None,
):
    return service.memory.page(
        scope = MemoryScope(account_id = account_id, role_id = role_id, conversation_id = conversation_id),
        request = SearchRequest(before = before, limit = 30),
    )


@router.get('/sources')
def sources(role_id: str, account_id: CurrentAccount, service: ApiServices):
    return {
        'sources': service.memory.sources(
            scope = MemoryScope(account_id = account_id, role_id = role_id),
        )
    }


@router.post('/search')
async def search(
    role_id: str, body: SearchRequest, account_id: CurrentAccount, service: ApiServices
):
    return await service.memory.search(
        scope = MemoryScope(account_id = account_id, role_id = role_id), request = body
    )


@router.get('/{message_id}/nearby')
def nearby(
    role_id: str,
    message_id: str,
    account_id: CurrentAccount,
    service: ApiServices,
    before: Annotated[int, Query(ge = 0, le = 20)] = 5,
    after: Annotated[int, Query(ge = 0, le = 20)] = 5,
    conversation_id: Annotated[str | None, Query(max_length = 64)] = None,
):
    return service.memory.expand(
        scope = MemoryScope(account_id = account_id, role_id = role_id, conversation_id = conversation_id),
        message_id = message_id,
        before = before,
        after = after,
    )
