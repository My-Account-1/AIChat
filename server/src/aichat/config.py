"""部署路径与可公开服务目录。"""

import os
import tomllib
from decimal import Decimal
from pathlib import Path
from typing import Literal

from dotenv import load_dotenv
from pydantic import BaseModel, Field, model_validator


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


class ModelPrice(BaseModel):
    """按配置价表估算，计费时保存版本与单价。"""

    version: str
    currency: str = 'CNY'
    input_per_million: Decimal = Field(ge = 0)
    cached_input_per_million: Decimal = Field(ge = 0)
    output_per_million: Decimal = Field(ge = 0)
    search_per_request: Decimal = Field(default = Decimal('0'), ge = 0)
    fetch_per_request: Decimal = Field(default = Decimal('0'), ge = 0)


class ModelService(BaseModel):
    """公开选择项与服务器调用配置通过稳定 ID 对应。"""

    id: str
    name: str
    model: str
    base_url: str
    api_key_env: str
    protocol: Literal['deepseek', 'openai'] = 'deepseek'
    thinking: bool = False
    temperature: float = Field(default = 0.8, ge = 0, le = 2)
    max_tokens: int = Field(default = 1536, ge = 128)
    capabilities: list[str] = []
    price: ModelPrice


class ChatOptions(BaseModel):
    """文本合并、近期上下文及发布节奏的服务器起点。"""

    quiet_seconds: float = Field(default = 1, ge = 0)
    merge_max_seconds: float = Field(default = 4, ge = 0)
    recent_token_budget: int = Field(default = 6000, ge = 128)
    max_parallel_roles: int = Field(default = 3, ge = 1)
    poll_seconds: float = Field(default = 0.2, gt = 0)
    request_timeout_seconds: float = Field(default = 90, gt = 0)
    tool_round_limit: int = Field(default = 4, ge = 1)
    decision_attempts: int = Field(default = 2, ge = 1)
    bubble_base_seconds: float = Field(default = 0.45, ge = 0)
    bubble_per_character: float = Field(default = 0.015, ge = 0)
    bubble_jitter_seconds: float = Field(default = 0.2, ge = 0)
    bubble_min_seconds: float = Field(default = 0.3, ge = 0)
    bubble_max_seconds: float = Field(default = 3.5, ge = 0)
    revocation_wait_seconds: float = Field(default = 3, ge = 0)


class Settings(BaseModel):
    """从配置文件加载，数据目录相对于该配置文件解析。"""

    server: ServerOptions = ServerOptions()
    catalog: Catalog = Catalog()
    models: list[ModelService] = []
    chat: ChatOptions = ChatOptions()
    env_file: Path | None = None

    @model_validator(mode = 'after')
    def publish_models(self):
        self.catalog.models = [
            ServiceEntry(id = model.id, name = model.name, capabilities = model.capabilities)
            for model in self.models
        ]
        return self

    @classmethod
    def load(cls, *, path: Path | None = None) -> 'Settings':
        config_path = path or Path(os.environ.get('AICHAT_CONFIG', 'config/default.toml'))
        settings = cls.model_validate(obj = tomllib.loads(config_path.read_text(encoding = 'utf-8')))
        settings.server.data_dir = (
            config_path.resolve().parent / settings.server.data_dir
        ).resolve()
        if settings.env_file is not None:
            load_dotenv(dotenv_path = config_path.resolve().parent / settings.env_file)
        return settings
