"""部署路径与可公开服务目录。"""

import json
import os
import tomllib
from decimal import Decimal
from pathlib import Path
from typing import Annotated, Literal
from uuid import UUID

from dotenv import load_dotenv
from pydantic import BaseModel, ConfigDict, Field, StringConstraints, model_validator

from aichat.contract import CHAT_TEXT_LIMIT, MOMENT_AUDIENCE_LIMIT, MOMENT_IMAGE_LIMIT, MOMENT_TEXT_LIMIT

ACTIVITY_LIMIT_MAX = Decimal('10000')
ACTIVITY_LIMIT_DECIMAL_PLACES = 4

PARSED_FORMATS = frozenset('.pdf .doc .docx .ppt .pptx .png .jpg .jpeg .webp .gif .bmp .tif .tiff'.split())
PLAIN_FORMATS = frozenset(
    '.txt .md .csv .tsv .json .xml .yaml .yml .log .py .js .ts .kt .java .c .cpp .h .rs .go .sql .sh .html .css .xlsx .xls .epub .mobi'.split()
)


class ServerOptions(BaseModel):
    """单实例服务器的部署及同步参数。"""

    host: str = '127.0.0.1'
    port: int = Field(default = 8000, ge = 1, le = 65535)
    path_prefix: str = Field(default = '', pattern = r'^(?:/[A-Za-z0-9_-]+)*$')
    data_dir: Path = Path('data')
    session_days: int = Field(default = 30, ge = 1)
    sync_page_size: int = Field(default = 100, ge = 1, le = 1000)
    sync_retention_days: int = Field(default = 14, ge = 1)
    heartbeat_seconds: int = Field(default = 20, ge = 1)
    login_attempts: int = Field(default = 5, ge = 1)
    login_cooldown_seconds: int = Field(default = 60, ge = 1)


class ServiceEntry(BaseModel):
    """客户端可选择的公开能力，不包含调用地址或密钥。"""

    id: str
    name: str
    capabilities: list[str] = []
    voices: list[str] = []


class TextLimits(BaseModel):
    """聊天和朋友圈编辑器使用与服务器相同的码点上限。"""

    message: int = CHAT_TEXT_LIMIT
    moment: int = MOMENT_TEXT_LIMIT


class MomentPublishLimits(BaseModel):
    """客户端发布页所用的正文、图片和指定好友上限。"""

    text: int = MOMENT_TEXT_LIMIT
    images: int = MOMENT_IMAGE_LIMIT
    audience: int = MOMENT_AUDIENCE_LIMIT


class ActivityLimitRules(BaseModel):
    """供额度编辑页校验人民币金额。"""

    max_amount: Decimal = ACTIVITY_LIMIT_MAX
    decimal_places: int = ACTIVITY_LIMIT_DECIMAL_PLACES


class Catalog(BaseModel):
    """服务器已配置的模型与辅助服务。"""

    models: list[ServiceEntry] = []
    speech_to_text: list[ServiceEntry] = []
    text_to_speech: list[ServiceEntry] = []
    media_limits: dict = {}
    text_limits: TextLimits = TextLimits()
    moment_publish_limits: MomentPublishLimits = MomentPublishLimits()
    activity_limit_rules: ActivityLimitRules = ActivityLimitRules()


EnvName = Annotated[str, StringConstraints(pattern = r'^[A-Za-z_][A-Za-z0-9_]*$')]


class CredentialOptions(BaseModel):
    """按账号绑定服务默认变量名和专用变量名。"""

    accounts: dict[UUID, dict[EnvName, EnvName]] = {}
    shared_index_key_env: EnvName | None = None
    public_sticker_account_id: UUID | None = None


class ModelPrice(BaseModel):
    """按配置价表估算，计费时保存版本与单价。"""

    version: str
    currency: Literal['CNY'] = 'CNY'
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
    api_key_env: EnvName
    protocol: Literal['deepseek', 'openai'] = 'deepseek'
    thinking: bool = False
    temperature: float = Field(default = 0.8, ge = 0, le = 2)
    max_tokens: int = Field(default = 1536, ge = 128)
    capabilities: list[str] = []
    price: ModelPrice


class SpeechService(BaseModel):
    """DeepSeek 与本机或第三方 OpenAI 兼容语音服务共用配置。"""

    id: str
    name: str
    protocol: Literal['deepseek', 'openai']
    base_url: str
    api_key_env: EnvName | None = None
    model: str = ''
    voices: list[str] = []
    currency: Literal['CNY'] = 'CNY'
    price_version: str = 'configured'
    per_hour: Decimal = Field(default = Decimal('0'), ge = 0)
    per_million_characters: Decimal = Field(default = Decimal('0'), ge = 0)


class MediaOptions(BaseModel):
    """上传上限、模型每轮输入量及实际启用的服务。"""

    image_bytes: int = Field(default = 8 * 1024**2, ge = 1024, le = 32 * 1024**2)
    file_bytes: int = Field(default = 32 * 1024**2, ge = 1024, le = 100 * 1024**2)
    voice_bytes: int = Field(default = 8 * 1024**2, ge = 1024, le = 8 * 1024**2)
    voice_seconds: int = Field(default = 120, ge = 1, le = 120)
    unpublished_retention_days: int = Field(default = 30, ge = 1)
    images_per_round: int = Field(default = 3, ge = 1, le = 8)
    files_per_round: int = Field(default = 2, ge = 1, le = 8)
    annotation_model: str = 'deepseek-flash'
    sticker_frames: int = Field(default = 3, ge = 1, le = 5)
    document_price_per_page: Decimal | None = Field(default = None, ge = 0)
    speech_to_text: list[SpeechService] = []
    text_to_speech: list[SpeechService] = []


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


class GroupOptions(BaseModel):
    """群聊合并窗口和候选规则。"""

    quiet_seconds: float = Field(default = 2, ge = 0)
    merge_max_seconds: float = Field(default = 6, ge = 0)
    expected_extra: float = Field(default = 1, ge = 0)
    silence_seconds: float = Field(default = 30, ge = 0)
    participation_seconds: float = Field(default = 300, gt = 0)
    max_members: int = Field(default = 30, ge = 1, le = 100)


ActivityScene = Literal['private', 'group', 'moments']
ActivityAmount = Annotated[
    Decimal, Field(ge = 0, le = ACTIVITY_LIMIT_MAX, decimal_places = ACTIVITY_LIMIT_DECIMAL_PLACES)
]


class SceneLimits(BaseModel):
    """账号各场景的人民币软额度，零表示暂停该场景的自主任务。"""

    private: ActivityAmount = Decimal('0.25')
    group: ActivityAmount = Decimal('0.75')
    moments: ActivityAmount = Decimal('0.25')


class ActivityOptions(BaseModel):
    """自主检查节奏和费用恢复规则。"""

    limits: SceneLimits = SceneLimits()
    scan_seconds: float = Field(default = 1, gt = 0)
    private_seconds: float = Field(default = 21600, gt = 0)
    group_seconds: float = Field(default = 14400, gt = 0)
    moment_browse_seconds: float = Field(default = 10800, gt = 0)
    moment_publish_seconds: float = Field(default = 86400, gt = 0)
    moment_batch: int = Field(default = 6, ge = 1, le = 20)
    moment_event_retry_seconds: float = Field(default = 30, gt = 0)
    jitter_fraction: float = Field(default = 0.25, ge = 0, lt = 1)
    unanswered_step: float = Field(default = 0.5, ge = 0)
    unanswered_max_factor: float = Field(default = 4, ge = 1)
    group_candidates: int = Field(default = 3, ge = 1, le = 30)
    recovery_seconds: float = Field(default = 86400, gt = 0)
    resume_min_seconds: float = Field(default = 30, ge = 0)
    resume_max_seconds: float = Field(default = 180, ge = 0)
    debt_delay_seconds: float = Field(default = 120, gt = 0)
    debt_max_seconds: float = Field(default = 3600, gt = 0)

    @model_validator(mode = 'after')
    def verify_ranges(self):
        if self.resume_min_seconds > self.resume_max_seconds:
            raise ValueError('恢复延迟的下限应小于或等于上限')
        if self.debt_delay_seconds > self.debt_max_seconds:
            raise ValueError('透支延迟的基础值应小于或等于上限')
        return self


class SemanticSearch(BaseModel):
    """阿里模型服务的独立连接与向量空间。"""

    base_url: str = 'https://dashscope.aliyuncs.com/api/v1/services'
    api_key_env: EnvName = 'DASHSCOPE_API_KEY'
    embedding_model: str = 'qwen3.7-text-embedding'
    dimension: int = Field(default = 2560, ge = 1)
    rerank_model: str = 'qwen3.7-text-rerank'
    batch_size: int = Field(default = 8, ge = 1, le = 10)
    timeout_seconds: float = Field(default = 6, gt = 0)
    price_version: str = 'configured'
    embedding_per_million: Decimal = Field(default = Decimal('0'), ge = 0)
    rerank_per_million: Decimal = Field(default = Decimal('0'), ge = 0)

    @property
    def embedding_signature(self) -> list[str | int]:
        """编码地址、模型与维度共同定义向量空间。"""
        return [self.base_url, self.embedding_model, self.dimension]

    @property
    def vector_space(self) -> str:
        """向量空间采用无歧义 JSON 序列标识。"""
        return json.dumps(
            obj = self.embedding_signature,
            ensure_ascii = False,
            separators = (',', ':'),
        )


class MemoryOptions(BaseModel):
    """控制片段边界、索引步幅与查询成本。"""

    semantic: SemanticSearch | None = None
    chunk_tokens: int = Field(default = 400, ge = 40, le = 2000)
    overlap_messages: int = Field(default = 2, ge = 0, le = 8)
    gap_seconds: int = Field(default = 1200, ge = 1)
    index_batch_size: int = Field(default = 32, ge = 1, le = 128)
    settle_seconds: float = Field(default = 2, ge = 0)
    poll_seconds: float = Field(default = 0.8, gt = 0)
    retry_seconds: float = Field(default = 30, gt = 0)
    candidates: int = Field(default = 16, ge = 1, le = 50)
    rerank_candidates: int = Field(default = 12, ge = 1, le = 32)
    semantic_min_similarity: float = Field(default = 0.30, ge = -1, le = 1)
    rerank_min_score: float = Field(default = 0.20, ge = 0, le = 1)
    context_budget: int = Field(default = 1200, ge = 0, le = 8000)
    neighbors: int = Field(default = 1, ge = 0, le = 5)


class Settings(BaseModel):
    """从配置文件加载，数据目录相对于该配置文件解析。"""

    model_config = ConfigDict(hide_input_in_errors = True)

    server: ServerOptions = ServerOptions()
    models: list[ModelService] = []
    chat: ChatOptions = ChatOptions()
    groups: GroupOptions = GroupOptions()
    activity: ActivityOptions = ActivityOptions()
    memory: MemoryOptions = MemoryOptions()
    media: MediaOptions = MediaOptions()
    credentials: CredentialOptions = CredentialOptions()
    env_file: Path | None = None

    @model_validator(mode = 'after')
    def verify_service_ids(self) -> 'Settings':
        """公开目录和实际调用按同一列表中的 ID 选择服务。"""
        for section, services in (
            ('models', self.models),
            ('media.speech_to_text', self.media.speech_to_text),
            ('media.text_to_speech', self.media.text_to_speech),
        ):
            seen: set[str] = set()
            for service in services:
                if service.id in seen:
                    raise ValueError(f'{section} 中的服务 ID {service.id!r} 重复')
                seen.add(service.id)
        return self

    def sticker_model(self) -> ModelService | None:
        return next(
            (model for model in self.models if model.id == self.media.annotation_model
             and 'vision' in model.capabilities),
            None,
        )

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
