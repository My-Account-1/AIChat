"""通信入口共用的业务实例与登录身份。"""

from dataclasses import dataclass
import hashlib
from typing import Annotated

from fastapi import Depends, Request
from starlette.concurrency import run_in_threadpool

from aichat.api.session_proof import SessionProof, validate_digest
from aichat.config import Settings
from aichat.modules.accounts import Accounts
from aichat.modules.activity.billing import ActivityBilling
from aichat.modules.characters import Characters
from aichat.modules.chat.conversations import ChatStore
from aichat.modules.contacts import HumanContacts
from aichat.modules.groups.relations import Groups
from aichat.modules.groups.shared import SharedGroups
from aichat.modules.media.assets import Assets
from aichat.modules.memory.search import Memory
from aichat.modules.moments.store import Moments
from aichat.modules.sync import LiveSignals, SyncLog
from aichat.storage.tables import DeviceSession


@dataclass
class Services:
    """启动入口统一组装，路由只调用业务 Interface。"""

    settings: Settings
    accounts: Accounts
    billing: ActivityBilling
    characters: Characters
    chat: ChatStore
    contacts: HumanContacts
    groups: Groups
    shared_groups: SharedGroups
    assets: Assets
    memory: Memory
    moments: Moments
    sync: SyncLog
    signals: LiveSignals
    proof: SessionProof


def services(request: Request) -> Services:
    return request.app.state.services


ApiServices = Annotated[Services, Depends(services)]


def signed_device(request: Request, service: ApiServices) -> DeviceSession:
    return service.proof.authenticate(connection = request)


SignedDevice = Annotated[DeviceSession, Depends(signed_device)]


async def current_device(request: Request, device: SignedDevice) -> DeviceSession:
    if 'content-digest' in request.headers:
        body = await request.body()
        digest = await run_in_threadpool(hashlib.sha256, body)
        validate_digest(connection = request, digest = digest.digest())
    return device


CurrentDevice = Annotated[DeviceSession, Depends(current_device)]


def current_account(device: CurrentDevice) -> str:
    return device.account_id


CurrentAccount = Annotated[str, Depends(current_account)]
