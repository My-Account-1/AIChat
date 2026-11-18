"""朋友圈账号侧的查询和写入入口。"""

from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Query
from pydantic import BaseModel, Field, StringConstraints
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount

Text = Annotated[str, StringConstraints(strip_whitespace = True, max_length = 4000)]


class NewPost(BaseModel):
    """受众为空值时使用当前好友，可显式指定角色列表。"""

    id: UUID
    text: Text = ''
    image_ids: list[UUID] = Field(default_factory = list, max_length = 9)
    audience: set[UUID] | None = Field(default = None, min_length = 1, max_length = 100)


class NewComment(BaseModel):
    """回复指向动态内具体一条评论。"""

    id: UUID
    text: Annotated[Text, Field(min_length = 1)]
    reply_to_comment_id: UUID | None = None
    mentioned_ids: set[UUID] = Field(default_factory = set, max_length = 50)


class Like(BaseModel):
    liked: bool


router = APIRouter(prefix = '/v1/moments')


@router.get('')
def feed(
    account_id: CurrentAccount, service: ApiServices,
    before: Annotated[int | None, Query(ge = 1)] = None,
    limit: Annotated[int, Query(ge = 1, le = 80)] = 30,
):
    return service.moments.feed(account_id = account_id, before = before, limit = limit)


@router.post('', status_code = 201)
async def publish(body: NewPost, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.moments.user_publish, account_id = account_id, post_id = str(body.id),
        text = body.text, images = list(dict.fromkeys(map(str, body.image_ids))),
        audience = sorted(map(str, body.audience)) if body.audience is not None else None,
    )
    service.signals.notify(account_id = account_id)
    return value


@router.put('/{post_id}/like')
async def like(post_id: UUID, body: Like, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(service.moments.user_like,
        account_id = account_id, post_id = str(post_id), liked = body.liked)
    service.signals.notify(account_id = account_id)
    return value


@router.get('/{post_id}/mentionable')
def mentionable(post_id: UUID, account_id: CurrentAccount, service: ApiServices):
    return {'role_ids': service.moments.mentionable(account_id = account_id, post_id = str(post_id))}


@router.post('/{post_id}/comments', status_code = 201)
async def comment(post_id: UUID, body: NewComment, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.moments.user_comment, account_id = account_id, post_id = str(post_id), text = body.text,
        comment_id = str(body.id), reply_to = str(body.reply_to_comment_id) if body.reply_to_comment_id else None,
        mentions = sorted(map(str, body.mentioned_ids)),
    )
    service.signals.notify(account_id = account_id)
    return value
