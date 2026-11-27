"""朋友圈账号侧的查询和写入入口。"""

from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Query
from pydantic import BaseModel, Field, StringConstraints
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount
from aichat.contract import MOMENT_AUDIENCE_LIMIT, MOMENT_IMAGE_LIMIT, MOMENT_TEXT_LIMIT
from aichat.modules.moments.interactions import COMMENT_PAGE_LIMIT, LIKE_PAGE_LIMIT

Text = Annotated[str, StringConstraints(strip_whitespace = True, max_length = MOMENT_TEXT_LIMIT)]


class NewPost(BaseModel):
    """受众为空值时使用当前好友，可显式指定角色列表。"""

    id: UUID
    text: str = Field(default = '', json_schema_extra = {'maxLength': MOMENT_TEXT_LIMIT})
    image_ids: list[UUID] = Field(default_factory = list, json_schema_extra = {'maxItems': MOMENT_IMAGE_LIMIT})
    audience: Annotated[
        set[UUID],
        Field(json_schema_extra = {'minItems': 1, 'maxItems': MOMENT_AUDIENCE_LIMIT}),
    ] | None = None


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
        text = body.text, images = list(map(str, body.image_ids)),
        audience = sorted(map(str, body.audience)) if body.audience is not None else None,
    )
    return value


@router.get('/{post_id}')
def detail(post_id: UUID, account_id: CurrentAccount, service: ApiServices):
    return service.moments.detail(account_id = account_id, post_id = str(post_id))


@router.get('/{post_id}/publication')
def publication(post_id: UUID, account_id: CurrentAccount, service: ApiServices):
    return service.moments.publication(account_id = account_id, post_id = str(post_id))


@router.get('/{post_id}/likes')
def likes(
    post_id: UUID, account_id: CurrentAccount, service: ApiServices,
    after: UUID | None = None,
    limit: Annotated[int, Query(ge = 1, le = LIKE_PAGE_LIMIT)] = LIKE_PAGE_LIMIT,
):
    return service.moments.likes(
        account_id = account_id,
        post_id = str(post_id),
        after = str(after) if after is not None else None,
        limit = limit,
    )


@router.put('/{post_id}/like')
async def like(post_id: UUID, body: Like, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(service.moments.user_like,
        account_id = account_id, post_id = str(post_id), liked = body.liked)
    return value


@router.get('/{post_id}/mentionable')
def mentionable(post_id: UUID, account_id: CurrentAccount, service: ApiServices):
    return {'role_ids': service.moments.mentionable(account_id = account_id, post_id = str(post_id))}


@router.get('/{post_id}/comments')
def comments(
    post_id: UUID, account_id: CurrentAccount, service: ApiServices,
    after: Annotated[int | None, Query(ge = 0)] = None,
    limit: Annotated[int, Query(ge = 1, le = COMMENT_PAGE_LIMIT)] = COMMENT_PAGE_LIMIT,
):
    return service.moments.comments(
        account_id = account_id,
        post_id = str(post_id),
        after = after,
        limit = limit,
    )


@router.post('/{post_id}/comments', status_code = 201)
async def comment(post_id: UUID, body: NewComment, account_id: CurrentAccount, service: ApiServices):
    value = await run_in_threadpool(
        service.moments.user_comment, account_id = account_id, post_id = str(post_id), text = body.text,
        comment_id = str(body.id), reply_to = str(body.reply_to_comment_id) if body.reply_to_comment_id else None,
        mentions = sorted(map(str, body.mentioned_ids)),
    )
    return value
