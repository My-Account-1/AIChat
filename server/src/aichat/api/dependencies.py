"""通信入口共用的业务实例与登录身份。"""

from dataclasses import dataclass
from typing import Annotated

from fastapi import Depends, HTTPException, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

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
    server_id: str


def services(request: Request) -> Services:
    return request.app.state.services


ApiServices = Annotated[Services, Depends(services)]
bearer = HTTPBearer(auto_error = False)


def credentials(value: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer)]) -> str:
    if value is None:
        raise HTTPException(status_code = 401, detail = '请登录')
    return value.credentials


BearerToken = Annotated[str, Depends(credentials)]


def current_account(token: BearerToken, service: ApiServices) -> str:
    return service.accounts.authenticate(token = token)


CurrentAccount = Annotated[str, Depends(current_account)]
