"""聊天发布、历史、已读位置与回复重试的通信入口。"""

from typing import Annotated

from fastapi import APIRouter, Query
from pydantic import BaseModel, Field, StringConstraints
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount
from aichat.modules.schemas import SendMessage


class ReadPosition(BaseModel):
    """已读位置在账号设备间单调前进。"""

    seq: int = Field(ge = 0)


router = APIRouter(prefix = '/v1/conversations')


@router.post('/{conversation_id}/messages')
async def send(
    conversation_id: str, body: SendMessage, account_id: CurrentAccount, service: ApiServices
):
    value = await run_in_threadpool(
        service.chat.send,
        account_id = account_id,
        conversation_id = conversation_id,
        message_id = body.id,
        text = body.text,
        mentioned_ids = frozenset(map(str, body.mentioned_ids)),
        reference_id = str(body.reference_id) if body.reference_id else None,
        nudge_target_id = str(body.nudge_target_id) if body.nudge_target_id else None,
        asset_id = str(body.asset_id) if body.asset_id else None,
        membership_id = str(body.membership_id) if body.membership_id else None,
    )
    recipients = await run_in_threadpool(
        service.chat.recipients, account_id = account_id, conversation_id = conversation_id,
    )
    for recipient in recipients:
        service.signals.notify(account_id = recipient)
    return value


@router.get('/shared-search')
def shared_search(
    account_id: CurrentAccount, service: ApiServices,
    query: Annotated[str, StringConstraints(strip_whitespace = True, min_length = 1, max_length = 200)],
    before: Annotated[int | None, Query(ge = 1)] = None,
    limit: Annotated[int, Query(ge = 1, le = 100)] = 40,
):
    return service.chat.search_shared(account_id = account_id, query = query, before = before, limit = limit)


@router.get('/{conversation_id}/messages')
def history(
    conversation_id: str,
    account_id: CurrentAccount,
    service: ApiServices,
    before: Annotated[int | None, Query(ge = 1)] = None,
    after: Annotated[int | None, Query(ge = 0)] = None,
    anchor_id: str | None = None,
    limit: Annotated[int, Query(ge = 1, le = 200)] = 100,
):
    return service.chat.history(
        account_id = account_id, conversation_id = conversation_id, before = before,
        after = after, anchor_id = anchor_id, limit = limit,
    )


@router.get('/{conversation_id}/messages/search')
def search(
    conversation_id: str, account_id: CurrentAccount, service: ApiServices,
    query: Annotated[str, StringConstraints(strip_whitespace = True, min_length = 1, max_length = 200)],
    before: Annotated[int | None, Query(ge = 1)] = None,
    limit: Annotated[int, Query(ge = 1, le = 100)] = 40,
):
    return service.chat.search(
        account_id = account_id, conversation_id = conversation_id, query = query, before = before, limit = limit,
    )


@router.put('/{conversation_id}/read')
async def mark_read(
    conversation_id: str, body: ReadPosition, account_id: CurrentAccount, service: ApiServices
):
    value = await run_in_threadpool(
        service.chat.mark_read, account_id = account_id, conversation_id = conversation_id, seq = body.seq
    )
    service.signals.notify(account_id = account_id)
    return value


@router.post('/{conversation_id}/retry', status_code = 204)
async def retry(
    conversation_id: str, account_id: CurrentAccount, service: ApiServices, role_id: str | None = None,
):
    await run_in_threadpool(
        service.chat.retry, account_id = account_id, conversation_id = conversation_id, role_id = role_id,
    )
    recipients = await run_in_threadpool(
        service.chat.recipients, account_id = account_id, conversation_id = conversation_id,
    )
    for recipient in recipients:
        service.signals.notify(account_id = recipient)
