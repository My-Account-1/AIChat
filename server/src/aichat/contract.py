"""服务器与客户端共同使用的版本和输入限制。"""

from enum import StrEnum

PROTOCOL_VERSION = 1
SIGNED_SESSION_CAPABILITY = 'device-signature-v1'
CHAT_TEXT_LIMIT = 8000
MOMENT_TEXT_LIMIT = 4000
MOMENT_IMAGE_LIMIT = 9
MOMENT_AUDIENCE_LIMIT = 100


class SyncKind(StrEnum):
    """同步报文允许发送的实体变化。"""

    PROFILE = 'profile.upsert'
    PRESET_DELETED = 'preset.deleted'
    MOMENT_PUBLISHED = 'moment.published'
    MOMENT_LIKE = 'moment.like'
    MOMENT_COMMENT = 'moment.comment'
    MOMENT_VISIBILITY = 'moment.visibility'
    CONVERSATION_HIDDEN = 'conversation.hidden'
    CONTACT = 'contact.upsert'
    SHARED_GROUP = 'shared_group.upsert'
    ROLE = 'role.upsert'
    CONVERSATION = 'conversation.upsert'
    GROUP = 'group.upsert'
    STICKER = 'sticker.upsert'
    MESSAGE = 'message.upsert'
    PRESET = 'preset.upsert'
    MEMORY = 'memory.upsert'
    ACTIVITY_LIMITS = 'activity_limits.upsert'
    DEFAULTS = 'defaults.upsert'

    @property
    def family(self) -> str:
        return self.value.partition('.')[0]

    @property
    def replays_current(self) -> bool:
        return self.family in {'conversation', 'contact', 'shared_group'}
