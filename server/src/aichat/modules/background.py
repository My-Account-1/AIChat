"""监督应用的常驻任务，并公开当前就绪状态。"""

import asyncio
import logging
import time
from collections.abc import Awaitable, Callable

logger = logging.getLogger(__name__)


class Background:
    """循环退出后有界退避并重新建立工作状态。"""

    def __init__(self, *, restart: Callable[[], None] | None = None) -> None:
        self.unavailable: set[str] = set()
        self.restart = restart

    async def supervise(self, *, name: str, serve: Callable[[], Awaitable[None]], core: bool) -> None:
        delay = 0.25
        failures = 0
        while True:
            started = time.monotonic()
            self.unavailable.discard(name)
            try:
                await serve()
                raise RuntimeError('常驻循环结束')
            except Exception:
                self.unavailable.add(name)
                logger.exception('后台任务 %s 退出', name)
                if time.monotonic() - started >= 30:
                    delay = 0.25
                    failures = 0
                failures += 1
                if core and self.restart is not None and failures >= 8:
                    logger.error('后台任务 %s 连续失败，交由部署进程重启', name)
                    self.restart()
                    return
                await asyncio.sleep(delay = delay)
                delay = min(30, delay * 2)
