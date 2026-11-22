"""角色配置、文本发布及模型决策的边界数据。"""

import base64
from typing import Literal
from uuid import UUID

from pydantic import BaseModel, Field, JsonValue, field_validator, model_validator


from aichat.contract import CHAT_TEXT_LIMIT, MOMENT_TEXT_LIMIT


def avatar_text(value: str | None) -> str | None:
    """账号和角色头像使用相同的轻量上传格式。"""
    if value is not None:
        try:
            content = base64.b64decode(s = value, validate = True)
        except ValueError as error:
            raise ValueError('头像格式无效') from error
        if not content.startswith((b'\xff\xd8\xff', b'\x89PNG\r\n\x1a\n')):
            raise ValueError('请选择 JPEG 或 PNG 图片')
    return value


class QuietHours(BaseModel):
    """按账号时区重复，起止值为当天零时以来的分钟数。"""

    start: int = Field(ge = 0, lt = 1440)
    end: int = Field(ge = 0, lt = 1440)

    @model_validator(mode = 'after')
    def distinct_times(self):
        if self.start == self.end:
            raise ValueError('静默的开始和结束时间应不同')
        return self


class RoleConfig(BaseModel):
    """预设只负责预填，创建角色时独立保存此配置。"""

    nickname: str = Field(min_length = 1, max_length = 64)
    persona: str = Field(min_length = 1, max_length = 12000)
    avatar: str | None = Field(default = None, max_length = 350000)
    prepare_model: str
    reply_model: str
    search_enabled: bool = False
    read_url_enabled: bool = False
    file_reading: bool = False
    stt_service: str | None = None
    tts_service: str | None = None
    tts_voice: str | None = None
    memory_budget: int | None = Field(default = None, ge = 0, le = 8000)
    proactive_private: bool = False
    unanswered_followup: bool = False
    browse_moments: bool = False
    publish_moments: bool = False
    quiet_hours: QuietHours | None = None

    @field_validator('avatar')
    @classmethod
    def validate_avatar(cls, value: str | None) -> str | None:
        return avatar_text(value)

    @field_validator('nickname', 'persona')
    @classmethod
    def meaningful_text(cls, value: str) -> str:
        if not value.strip():
            raise ValueError('请填写内容')
        return value.strip()


class RoleWrite(BaseModel):
    """备注属于用户显示配置，与角色自我身份分离。"""

    config: RoleConfig
    remark: str = Field(default = '', max_length = 64)


class RoleFieldEdit(BaseModel):
    """期望值用于按字段合并两个设备的角色编辑。"""

    before: JsonValue
    value: JsonValue


class RolePatch(BaseModel):
    """角色配置仅提交本次实际修改的字段。"""

    config: dict[str, RoleFieldEdit]

    @field_validator('config')
    @classmethod
    def known_fields(cls, value: dict[str, RoleFieldEdit]) -> dict[str, RoleFieldEdit]:
        if value.keys() - RoleConfig.model_fields.keys():
            raise ValueError('角色配置含有未知字段')
        return value


class RoleRemark(BaseModel):
    """备注独立更新，只影响用户侧展示。"""

    before: str = Field(max_length = 64)
    remark: str = Field(max_length = 64)


class SendMessage(BaseModel):
    """客户端重试沿用同一消息 UUID。"""

    id: str = Field(min_length = 36, max_length = 36)
    text: str = Field(default = '', max_length = CHAT_TEXT_LIMIT)
    mentioned_ids: set[UUID] = Field(default_factory = set, max_length = 100)
    reference_id: UUID | None = None
    nudge_target_id: UUID | None = None
    asset_id: UUID | None = None
    membership_id: UUID | None = None

    @field_validator('id')
    @classmethod
    def message_uuid(cls, value: str) -> str:
        return str(UUID(value))

    @model_validator(mode = 'after')
    def content(self):
        if self.nudge_target_id:
            if self.text or self.mentioned_ids or self.reference_id or self.asset_id:
                raise ValueError('拍一拍作为单独消息发送')
        elif not self.text.strip() and self.asset_id is None:
            raise ValueError('消息不能为空')
        return self


class NextAction(BaseModel):
    """记录继续的意图、等待事件或结束交流。"""

    kind: Literal['continue', 'wait', 'end']
    delay_seconds: int | None = Field(default = None, ge = 1, le = 2592000)
    intent: str = Field(default = '', max_length = 2000)

    @model_validator(mode = 'after')
    def continuation(self):
        if self.kind == 'continue' and (self.delay_seconds is None or not self.intent.strip()):
            raise ValueError('继续交流需要时间与意图')
        return self


class DirectedBubble(BaseModel):
    """角色可选语音或表情，群聊另提供明确指向。"""

    text: str = Field(default = '', max_length = MOMENT_TEXT_LIMIT)
    mentioned_ids: list[UUID] = Field(default_factory = list, max_length = 30)
    reference_id: UUID | None = None
    nudge_target_id: UUID | None = None
    sticker_id: UUID | None = None
    voice: bool = False

    @model_validator(mode = 'after')
    def content(self):
        if self.nudge_target_id:
            if self.text or self.mentioned_ids or self.reference_id or self.sticker_id or self.voice:
                raise ValueError('拍一拍作为独立气泡')
        elif self.sticker_id and self.voice:
            raise ValueError('一条气泡只能使用一种媒体')
        elif not self.text.strip() and self.sticker_id is None:
            raise ValueError('请提供消息正文')
        return self


class ReplyMessages(BaseModel):
    """消息可以为空以表达沉默，气泡按列表顺序发布。"""

    messages: list[str | DirectedBubble] = Field(max_length = 8)

    @field_validator('messages')
    @classmethod
    def valid_bubbles(cls, values: list[str | DirectedBubble]) -> list[str | DirectedBubble]:
        if any(
            isinstance(value, str) and (not value.strip() or len(value) > MOMENT_TEXT_LIMIT) for value in values
        ):
            raise ValueError('每条消息需为有效短文本')
        return values


class ReplyResult(ReplyMessages):
    """有效回复同时包含交流内容及明确的下一步。"""

    next_action: NextAction
