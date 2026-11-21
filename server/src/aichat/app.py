"""应用生命周期与依赖组装入口。"""

import asyncio
from collections.abc import Callable
from contextlib import asynccontextmanager
from functools import partial
from importlib.metadata import version

import httpx
from fastapi import FastAPI
from fastapi.responses import JSONResponse

from aichat.adapters.chat_completions import CompletionGateway
from aichat.adapters.credentials import CredentialFailure, Credentials
from aichat.adapters.dashscope import DashScope
from aichat.adapters.media import MediaGateway
from aichat.api import accounts, characters, chats, contacts, groups, media, memory, moments, realtime, shared_groups
from aichat.api.dependencies import Services
from aichat.api.session_proof import SessionProof
from aichat.config import Settings
from aichat.modules.accounts import AccountError, Accounts
from aichat.modules.activity.billing import ActivityBilling
from aichat.modules.activity.schedule import ActivitySchedule
from aichat.modules.background import Background
from aichat.modules.characters import Characters
from aichat.modules.chat.conversations import ChatStore
from aichat.modules.contacts import HumanContacts
from aichat.modules.chat.execution import ReplyWorker
from aichat.modules.chat.replies import ReplyEngine
from aichat.modules.chat.tasks import ReplyStore
from aichat.modules.groups.relations import Groups
from aichat.modules.groups.routing import GroupRouter
from aichat.modules.groups.shared import SharedGroups
from aichat.modules.media.assets import Assets
from aichat.modules.media.processing import MediaProcessor
from aichat.modules.memory.index import MemoryIndex
from aichat.modules.memory.search import Memory
from aichat.modules.moments.activities import MomentActivity
from aichat.modules.moments.store import Moments
from aichat.modules.sync import LiveSignals, SyncLog
from aichat.storage.database import Database
from aichat.storage.tables import Account


def create_app(
    *,
    settings: Settings | None = None,
    completion_client: httpx.AsyncClient | None = None,
    retrieval_client: httpx.AsyncClient | None = None,
    media_client: httpx.AsyncClient | None = None,
    restart: Callable[[], None] | None = None,
) -> FastAPI:
    """单 worker 共享调度与实时信号，持久性由数据库承担。"""
    actual = settings or Settings.load()
    database = Database(directory = actual.server.data_dir)
    credentials = Credentials(settings = actual)
    sticker_account = actual.credentials.public_sticker_account_id
    if sticker_account is not None:
        with database.session() as session:
            exists = session.get(entity = Account, ident = str(sticker_account)) is not None
        if not exists:
            database.engine.dispose()
            raise ValueError('公共表情标注的归属账号不存在')
    assets = Assets(database = database, options = actual.media, annotate = actual.sticker_model() is not None)
    account_module = Accounts(database = database, options = actual.server)
    chat = ChatStore(database = database)
    billing = ActivityBilling(database = database, options = actual.activity)
    activity = ActivitySchedule(
        database = database, options = actual.activity, billing = billing,
        participation_seconds = actual.groups.participation_seconds,
    )
    store = ReplyStore(
        chat = chat,
        options = actual.chat,
        groups = GroupRouter(database = database, options = actual.groups),
        activity = activity,
    )
    signals = LiveSignals()
    sync = SyncLog(database = database, page_size = actual.server.sync_page_size,
                  retention_days = actual.server.sync_retention_days)
    client = completion_client or httpx.AsyncClient(timeout = actual.chat.request_timeout_seconds)
    media_http = media_client or httpx.AsyncClient(timeout = 180)
    retrieval_http = retrieval_client or httpx.AsyncClient()
    semantic = (
        DashScope(
            config = actual.memory.semantic, client = retrieval_http, database = database,
            credentials = credentials,
        )
        if actual.memory.semantic is not None
        else None
    )
    index = MemoryIndex(database = database, options = actual.memory, semantic = semantic)
    index.initialize()
    memories = Memory(database = database, options = actual.memory, semantic = semantic)
    completions = CompletionGateway(database = database, client = client, credentials = credentials)
    processing = MediaProcessor(
        assets = assets, settings = actual, gateway = MediaGateway(client = media_http),
        credentials = credentials, completions = completions,
    )
    engine = ReplyEngine(
        gateway = completions,
        settings = actual,
        memory = memories,
        media = processing,
    )
    moment_store = Moments(database = database)
    moment_activity = MomentActivity(
        moments = moment_store, schedule = activity, settings = actual,
        gateway = completions, memory = memories, media = processing,
    )
    worker = ReplyWorker(store = store, engine = engine, settings = actual, signals = signals, moments = moment_activity)
    background = Background(restart = restart)

    @asynccontextmanager
    async def lifespan(app):
        loop = asyncio.get_running_loop()
        database.on_sync_commit = partial(loop.call_soon_threadsafe, signals.notify_committed)
        processing.recover()
        loops = (
            ('replies', worker.serve, True),
            ('index', index.serve, True),
            ('moment_index', memories.moments.serve, True),
            ('assets', assets.serve, False),
            ('sync_retention', sync.serve, False),
        )
        if processing.annotation_model is not None:
            loops += (('sticker_label', partial(processing.serve, model = processing.annotation_model), True),)
        tasks = [
            asyncio.create_task(coro = background.supervise(name = name, serve = serve, core = core))
            for name, serve, core in loops
        ]
        try:
            yield
        finally:
            database.on_sync_commit = None
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions = True)
            await client.aclose()
            await retrieval_http.aclose()
            await media_http.aclose()
            database.engine.dispose()

    shared = SharedGroups(
        chat = chat, confirmation_seconds = actual.chat.revocation_wait_seconds, max_roles = actual.groups.max_members,
        activity = activity,
    )
    app = FastAPI(title = 'AIChat', version = version('aichat-server'), lifespan = lifespan)

    @app.get(actual.server.path_prefix + '/ready')
    async def readiness():
        return JSONResponse(
            status_code = 503 if background.unavailable else 200,
            content = {'unavailable': sorted(background.unavailable)},
        )

    app.state.services = Services(
        settings = actual,
        accounts = account_module,
        billing = billing,
        characters = Characters(
            database = database, settings = actual, credentials = credentials, chat = chat, shared_groups = shared,
        ),
        chat = chat,
        groups = Groups(chat = chat, settings = actual, activity = activity),
        shared_groups = shared,
        contacts = HumanContacts(chat = chat),
        assets = assets,
        memory = memories,
        moments = moment_store,
        sync = sync,
        signals = signals,
        proof = SessionProof(accounts = account_module, server_id = database.server_id),
    )

    @app.exception_handler(AccountError)
    async def account_error(request, error: AccountError):
        return JSONResponse(
            status_code = error.status, content = {'detail': error.message, 'code': error.code},
        )

    @app.exception_handler(CredentialFailure)
    async def provider_credential_error(request, error: CredentialFailure):
        return JSONResponse(
            status_code = error.status,
            content = {'detail': str(error), 'code': 'provider_' + error.reason},
        )

    for router in (
        accounts.router,
        characters.router,
        chats.router,
        contacts.router,
        groups.router,
        shared_groups.router,
        media.router,
        memory.router,
        moments.router,
        realtime.router,
    ):
        app.include_router(router = router, prefix = actual.server.path_prefix)
    return app
