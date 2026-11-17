"""应用生命周期与依赖组装入口。"""

import asyncio
from contextlib import asynccontextmanager

import httpx
from fastapi import FastAPI
from fastapi.responses import JSONResponse

from aichat.adapters.chat_completions import CompletionGateway
from aichat.api import accounts, characters, chats, realtime
from aichat.api.dependencies import Services
from aichat.config import Settings
from aichat.modules.accounts import AccountError, Accounts
from aichat.modules.characters import Characters
from aichat.modules.chat.conversations import ChatStore
from aichat.modules.chat.execution import ReplyWorker
from aichat.modules.chat.replies import ReplyEngine
from aichat.modules.chat.tasks import ReplyStore
from aichat.modules.sync import LiveSignals, SyncLog
from aichat.storage.database import Database


def create_app(
    *, settings: Settings | None = None, completion_client: httpx.AsyncClient | None = None
) -> FastAPI:
    """单 worker 共享调度与实时信号，持久性由数据库承担。"""
    actual = settings or Settings.load()
    database = Database(directory = actual.server.data_dir)
    account_module = Accounts(database = database, options = actual.server)
    chat = ChatStore(database = database)
    store = ReplyStore(chat = chat, options = actual.chat)
    signals = LiveSignals()
    client = completion_client or httpx.AsyncClient(timeout = actual.chat.request_timeout_seconds)
    engine = ReplyEngine(
        gateway = CompletionGateway(database = database, client = client), settings = actual
    )
    worker = ReplyWorker(store = store, engine = engine, settings = actual, signals = signals)

    @asynccontextmanager
    async def lifespan(app):
        task = asyncio.create_task(coro = worker.serve())
        try:
            yield
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions = True)
            await client.aclose()
            database.engine.dispose()

    app = FastAPI(title = 'AIChat', version = '0.2.0', lifespan = lifespan)
    app.state.services = Services(
        settings = actual,
        accounts = account_module,
        characters = Characters(database = database, settings = actual, chat = chat),
        chat = chat,
        sync = SyncLog(database = database, page_size = actual.server.sync_page_size),
        signals = signals,
        server_id = database.server_id,
    )

    @app.exception_handler(AccountError)
    async def account_error(request, error: AccountError):
        return JSONResponse(status_code = error.status, content = {'detail': error.message})

    for router in (accounts.router, characters.router, chats.router, realtime.router):
        app.include_router(router = router)
    return app
