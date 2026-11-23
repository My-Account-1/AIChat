"""附件、素材标注和独立媒体服务计费。"""

from sqlalchemy import JSON, ForeignKey, Index
from sqlalchemy.orm import Mapped, mapped_column

from aichat.storage.tables import Base


class Asset(Base):
    """字节存于数据目录，素材身份、所属账号与展示资料存于数据库。"""

    __tablename__ = 'assets'
    id: Mapped[str] = mapped_column(primary_key = True)
    owner_id: Mapped[str | None] = mapped_column(ForeignKey('accounts.id'), index = True)
    kind: Mapped[str]
    name: Mapped[str]
    mime: Mapped[str]
    size: Mapped[int]
    digest: Mapped[str]
    duration_ms: Mapped[int | None]
    transcript_source: Mapped[str | None]
    animated: Mapped[bool] = mapped_column(default = False)
    description: Mapped[str] = mapped_column(default = '')
    tags: Mapped[list] = mapped_column(JSON, default = list)
    status: Mapped[str] = mapped_column(default = 'ready')
    created_at: Mapped[str]


class MessageAsset(Base):
    """同一素材可在消息中多次出现，原记录引用保持稳定。"""

    __tablename__ = 'message_assets'
    message_id: Mapped[str] = mapped_column(ForeignKey('messages.id'), primary_key = True)
    asset_id: Mapped[str] = mapped_column(ForeignKey('assets.id'), index = True)


class MediaNote(Base):
    """转写按语音服务复用，图片描述与短暂处理错误按来源保存。"""

    __tablename__ = 'media_notes'
    asset_id: Mapped[str] = mapped_column(ForeignKey('assets.id'), primary_key = True)
    source: Mapped[str] = mapped_column(primary_key = True)
    status: Mapped[str]
    text: Mapped[str] = mapped_column(default = '')
    updated_at: Mapped[float]


class IndexDirty(Base):
    """已索引消息获得派生媒体文字时，重新计算其会话的派生索引。"""

    __tablename__ = 'memory_dirty_conversations'
    conversation_id: Mapped[str] = mapped_column(ForeignKey('conversations.id'), primary_key = True)
    from_seq: Mapped[int]


class MediaCall(Base):
    """保留文件解析、识别、合成与标注的用量和价表。"""

    __tablename__ = 'media_calls'
    __table_args__ = (Index('media_calls_account_created', 'account_id', 'created_at'),)
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str | None] = mapped_column(ForeignKey('accounts.id'))
    task_id: Mapped[str | None] = mapped_column(ForeignKey('reply_tasks.id'))
    autonomous_scene: Mapped[str | None]
    asset_id: Mapped[str | None] = mapped_column(ForeignKey('assets.id'))
    operation: Mapped[str]
    service_id: Mapped[str]
    price: Mapped[dict] = mapped_column(JSON)
    usage: Mapped[dict | None] = mapped_column(JSON)
    estimated_cost: Mapped[str | None]
    status: Mapped[str]
    created_at: Mapped[str]
    error: Mapped[str | None]
