"""受认证的附件传输和表情目录。"""

import hashlib
from tempfile import SpooledTemporaryFile
from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, Query, Request
from fastapi.responses import FileResponse
from starlette.concurrency import run_in_threadpool

from aichat.api.dependencies import ApiServices, CurrentAccount, SignedDevice
from aichat.api.session_proof import validate_digest
from aichat.modules.accounts import AccountError

router = APIRouter(prefix = '/v1')


@router.put('/assets/{asset_id}')
async def upload(
    asset_id: UUID,
    kind: Literal['image', 'file', 'voice', 'sticker'],
    name: Annotated[str, Query(min_length = 1, max_length = 240)],
    request: Request,
    device: SignedDevice,
    service: ApiServices,
):
    limit = service.assets.limit(kind = kind)
    size = 0
    digest = hashlib.sha256()
    with SpooledTemporaryFile(max_size = 1024**2) as payload:
        async for chunk in request.stream():
            size += len(chunk)
            if size > limit:
                raise AccountError(message = '附件超过服务器大小限制', status = 413)
            digest.update(chunk)
            await run_in_threadpool(payload.write, chunk)
        validate_digest(connection = request, digest = digest.digest())
        payload.seek(0)
        value = await run_in_threadpool(
            service.assets.save,
            stream = payload,
            asset_id = str(asset_id),
            account_id = device.account_id,
            kind = kind,
            name = name,
        )
    if kind == 'sticker':
        service.signals.notify(account_id = device.account_id)
    return value


@router.get('/assets/{asset_id}')
def download(asset_id: UUID, account_id: CurrentAccount, service: ApiServices):
    asset = service.assets.get(account_id = account_id, asset_id = str(asset_id))
    return FileResponse(
        path = service.assets.path(asset_id = asset.id),
        filename = asset.name,
        media_type = asset.mime,
        headers = {
            'X-Content-Type-Options': 'nosniff',
            'Cache-Control': 'private, max-age=31536000, immutable',
        },
    )


@router.get('/stickers')
def stickers(account_id: CurrentAccount, service: ApiServices):
    return {'stickers': service.assets.stickers(account_id = account_id)}
