"""可重建聊天索引及独立的原始消息关联。"""

from sqlalchemy import ForeignKey, Index, LargeBinary, UniqueConstraint
from sqlalchemy.orm import Mapped, mapped_column

from aichat.storage.tables import Base


class MemorySourceSetting(Base):
    """角色创建者对指定来源的跨会话读取设置。"""

    __tablename__ = 'memory_source_settings'
    role_id: Mapped[str] = mapped_column(ForeignKey('roles.id'), primary_key = True)
    source_id: Mapped[str] = mapped_column(primary_key = True)
    allowed: Mapped[bool]


class MessageMention(Base):
    """原生提及绑定真实身份，正文里的普通称呼独立检索。"""

    __tablename__ = 'message_mentions'
    message_id: Mapped[str] = mapped_column(ForeignKey('messages.id'), primary_key = True)
    target_id: Mapped[str] = mapped_column(primary_key = True)


class MessageReference(Base):
    """引用关联在索引重建后仍然保留。"""

    __tablename__ = 'message_references'
    message_id: Mapped[str] = mapped_column(ForeignKey('messages.id'), primary_key = True)
    target_id: Mapped[str] = mapped_column(ForeignKey('messages.id'))


class MemoryText(Base):
    """规范化副本及其原消息标识。"""

    __tablename__ = 'memory_texts'
    message_id: Mapped[str] = mapped_column(ForeignKey('messages.id'), primary_key = True)
    body: Mapped[str]


class IndexProgress(Base):
    """游标与末尾片段在同一事务推进。"""

    __tablename__ = 'memory_progress'
    conversation_id: Mapped[str] = mapped_column(
        ForeignKey('conversations.id'),
        primary_key = True,
    )
    last_seq: Mapped[int]


class IndexVersion(Base):
    """记录派生索引的切分规则及向量空间。"""

    __tablename__ = 'memory_version'
    id: Mapped[int] = mapped_column(primary_key = True)
    signature: Mapped[str]


class SearchChunk(Base):
    """连续片段及绑定在当前向量空间的 float32 数据。"""

    __tablename__ = 'search_chunks'
    __table_args__ = (UniqueConstraint('conversation_id', 'ordinal'),)
    id: Mapped[int] = mapped_column(primary_key = True)
    conversation_id: Mapped[str] = mapped_column(ForeignKey('conversations.id'))
    ordinal: Mapped[int]
    first_seq: Mapped[int]
    last_seq: Mapped[int]
    body: Mapped[str]
    tokens: Mapped[int]
    vector: Mapped[bytes | None] = mapped_column(LargeBinary)
    vector_space: Mapped[str | None]


class ChunkSource(Base):
    """保存每个片段原文的顺序及其规范化文本区间。"""

    __tablename__ = 'chunk_sources'
    __table_args__ = (Index('chunk_sources_message', 'message_id'),)
    chunk_id: Mapped[int] = mapped_column(
        ForeignKey('search_chunks.id', ondelete = 'CASCADE'),
        primary_key = True,
    )
    position: Mapped[int] = mapped_column(primary_key = True)
    message_id: Mapped[str] = mapped_column(ForeignKey('memory_texts.message_id'))
    start: Mapped[int]
    end: Mapped[int]
