"""部署路径与可公开服务目录。"""

import os
import tomllib
from pathlib import Path

from pydantic import BaseModel, Field


class ServerOptions(BaseModel):
    """单实例服务器的部署及同步参数。"""

    host: str = '127.0.0.1'
    port: int = Field(default = 8000, ge = 1, le = 65535)
    data_dir: Path = Path('data')
    session_days: int = Field(default = 30, ge = 1)
    sync_page_size: int = Field(default = 100, ge = 1, le = 1000)
    heartbeat_seconds: int = Field(default = 20, ge = 1)
    login_attempts: int = Field(default = 5, ge = 1)
    login_cooldown_seconds: int = Field(default = 60, ge = 1)


class ServiceEntry(BaseModel):
    """客户端可选择的公开能力，不包含调用地址或密钥。"""

    id: str
    name: str
    capabilities: list[str] = []


class Catalog(BaseModel):
    """服务器已配置的模型与辅助服务。"""

    models: list[ServiceEntry] = []
    speech_to_text: list[ServiceEntry] = []
    text_to_speech: list[ServiceEntry] = []


class Settings(BaseModel):
    """从配置文件加载，数据目录相对于该配置文件解析。"""

    server: ServerOptions = ServerOptions()
    catalog: Catalog = Catalog()

    @classmethod
    def load(cls, *, path: Path | None = None) -> 'Settings':
        config_path = path or Path(os.environ.get('AICHAT_CONFIG', 'config/default.toml'))
        settings = cls.model_validate(obj = tomllib.loads(config_path.read_text(encoding = 'utf-8')))
        settings.server.data_dir = (
            config_path.resolve().parent / settings.server.data_dir
        ).resolve()
        return settings
