"""应用生命周期与依赖组装入口。"""

import asyncio
from contextlib import asynccontextmanager
from importlib.metadata import version

import httpx
from fastapi import FastAPI
from fastapi.responses import JSONResponse

from aichat.adapters.chat_completions import CompletionGateway
from aichat.adapters.dashscope import DashScope
from aichat.adapters.media import MediaGateway
from aichat.api import accounts, characters, chats, groups, media, memory, moments, realtime
from aichat.api.dependencies import Services
from aichat.config import Settings
from aichat.modules.accounts import AccountError, Accounts
from aichat.modules.activity.billing import ActivityBilling
from aichat.modules.activity.schedule import ActivitySchedule
from aichat.modules.characters import Characters
from aichat.modules.chat.conversations import ChatStore
from aichat.modules.chat.execution import ReplyWorker
from aichat.modules.chat.replies import ReplyEngine
from aichat.modules.chat.tasks import ReplyStore
from aichat.modules.groups.relations import Groups
from aichat.modules.groups.routing import GroupRouter
from aichat.modules.media.assets import Assets
from aichat.modules.media.processing import MediaProcessor
from aichat.modules.memory.index import MemoryIndex
from aichat.modules.memory.search import Memory
from aichat.modules.moments.activities import MomentActivity
from aichat.modules.moments.store import Moments
from aichat.modules.sync import LiveSignals, SyncLog
from aichat.storage.database import Database


def create_app(
    *,
    settings: Settings | None = None,
    completion_client: httpx.AsyncClient | None = None,
    retrieval_client: httpx.AsyncClient | None = None,
    media_client: httpx.AsyncClient | None = None,
) -> FastAPI:
    """单 worker 共享调度与实时信号，持久性由数据库承担。"""
    actual = settings or Settings.load()
    database = Database(directory = actual.server.data_dir)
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
    client = completion_client or httpx.AsyncClient(timeout = actual.chat.request_timeout_seconds)
    media_http = media_client or httpx.AsyncClient(timeout = 180)
    retrieval_http = retrieval_client or httpx.AsyncClient()
    semantic = (
        DashScope(config = actual.memory.semantic, client = retrieval_http, database = database)
        if actual.memory.semantic is not None
        else None
    )
    index = MemoryIndex(database = database, options = actual.memory, semantic = semantic)
    index.initialize()
    memories = Memory(database = database, options = actual.memory, semantic = semantic)
    completions = CompletionGateway(database = database, client = client)
    processing = MediaProcessor(
        assets = assets, settings = actual, gateway = MediaGateway(client = media_http),
        completions = completions, signals = signals,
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
        gateway = completions, memory = memories, media = processing, signals = signals,
    )
    worker = ReplyWorker(store = store, engine = engine, settings = actual, signals = signals, moments = moment_activity)

    @asynccontextmanager
    async def lifespan(app):
        tasks = [asyncio.create_task(coro = method()) for method in (
            processing.serve, worker.serve, index.serve, memories.moments.serve, assets.serve,
        )]
        try:
            yield
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions = True)
            await client.aclose()
            await retrieval_http.aclose()
            await media_http.aclose()
            database.engine.dispose()

    app = FastAPI(title = 'AIChat', version = version('aichat-server'), lifespan = lifespan)
    app.state.services = Services(
        settings = actual,
        accounts = account_module,
        billing = billing,
        characters = Characters(database = database, settings = actual, chat = chat),
        chat = chat,
        groups = Groups(chat = chat, settings = actual),
        assets = assets,
        memory = memories,
        moments = moment_store,
        sync = SyncLog(database = database, page_size = actual.server.sync_page_size),
        signals = signals,
        server_id = database.server_id,
    )

    @app.exception_handler(AccountError)
    async def account_error(request, error: AccountError):
        return JSONResponse(status_code = error.status, content = {'detail': error.message})

    for router in (
        accounts.router,
        characters.router,
        chats.router,
        groups.router,
        media.router,
        memory.router,
        moments.router,
        realtime.router,
    ):
        app.include_router(router = router)
    return app
