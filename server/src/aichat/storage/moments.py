"""朋友圈正式记录、冻结范围与活动位置。"""

from sqlalchemy import JSON, ForeignKey, Index
from sqlalchemy.orm import Mapped, mapped_column

from aichat.storage.tables import Base


class MomentRecord(Base):
    """动态和评论共用序号，关系截止值同时约束两类记录。"""

    __tablename__ = 'moment_records'
    __table_args__ = (
        Index('moment_account_post_seq', 'account_id', 'post_id', 'seq'),
        Index('moment_comment_authors', 'account_id', 'post_id', 'author_id'),
        Index('moment_comment_replies', 'reply_to_comment_id'),
        {'sqlite_autoincrement': True},
    )
    seq: Mapped[int] = mapped_column(primary_key = True)
    id: Mapped[str] = mapped_column(unique = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    author_id: Mapped[str]
    author_name: Mapped[str]
    post_id: Mapped[str | None] = mapped_column(ForeignKey('moment_records.id'))
    reply_to_comment_id: Mapped[str | None] = mapped_column(ForeignKey('moment_records.id'))
    text: Mapped[str]
    audience: Mapped[list | None] = mapped_column(JSON(none_as_null = True))
    images: Mapped[list] = mapped_column(JSON, default = list)
    mentions: Mapped[list] = mapped_column(JSON, default = list)
    created_at: Mapped[str]
    task_id: Mapped[str | None] = mapped_column(ForeignKey('reply_tasks.id'))
    like_cursor: Mapped[int] = mapped_column(default = 0)


class MomentLike(Base):
    """点赞按动态和身份唯一。"""

    __tablename__ = 'moment_likes'
    post_id: Mapped[str] = mapped_column(ForeignKey('moment_records.id'), primary_key = True)
    author_id: Mapped[str] = mapped_column(primary_key = True)


class MomentRange(Base):
    """按观看者与动态作者保存最近一次失去资格时的序号。"""

    __tablename__ = 'moment_ranges'
    viewer_id: Mapped[str] = mapped_column(ForeignKey('roles.id'), primary_key = True)
    author_id: Mapped[str] = mapped_column(primary_key = True)
    through: Mapped[int]


class MomentClock(Base):
    """浏览与发布独立计时，响应由正式评论驱动。"""

    __tablename__ = 'moment_clocks'
    role_id: Mapped[str] = mapped_column(ForeignKey('roles.id'), primary_key = True)
    kind: Mapped[str] = mapped_column(primary_key = True)
    due_at: Mapped[float | None]
    explicit: Mapped[bool] = mapped_column(default = False)
    intent: Mapped[str] = mapped_column(default = '')
    intent_revision: Mapped[int | None]
    focus_ids: Mapped[list[str]] = mapped_column(JSON, default = list)


class MomentSeen(Base):
    """观看位置逐条关联，关系恢复时仍能发现以前不可见的动态。"""

    __tablename__ = 'moment_seen'
    role_id: Mapped[str] = mapped_column(ForeignKey('roles.id'), primary_key = True)
    record_id: Mapped[str] = mapped_column(ForeignKey('moment_records.id'), primary_key = True)


class MomentEvent(Base):
    """一次直接触发独立记录，恢复后合并读取。"""

    __tablename__ = 'moment_events'
    role_id: Mapped[str] = mapped_column(ForeignKey('roles.id'), primary_key = True)
    comment_id: Mapped[str] = mapped_column(ForeignKey('moment_records.id'), primary_key = True)
    user_input: Mapped[bool]
    handled: Mapped[bool] = mapped_column(default = False)


class MomentIndex(Base):
    """每条动态或评论单独编码，来源边界由正式记录提供。"""

    __tablename__ = 'moment_index'
    seq: Mapped[int] = mapped_column(ForeignKey('moment_records.seq'), primary_key = True)
    body: Mapped[str]
    vector: Mapped[bytes | None]
    vector_space: Mapped[str | None]
