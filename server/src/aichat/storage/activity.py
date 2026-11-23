"""账号额度与检索供应商用量。"""

from sqlalchemy import JSON, ForeignKey, Index
from sqlalchemy.orm import Mapped, mapped_column

from aichat.storage.tables import Base


class ActivityLimits(Base):
    """用户保存的场景总额度，缺少配置时读取服务器默认值。"""

    __tablename__ = 'activity_limits'
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'), primary_key = True)
    limits: Mapped[dict] = mapped_column(JSON)


class RetrievalCall(Base):
    """查询及索引分别记录实际供应商用量与请求时价格。"""

    __tablename__ = 'retrieval_calls'
    __table_args__ = (Index('retrieval_calls_account_created', 'account_id', 'created_at'),)
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str | None] = mapped_column(ForeignKey('accounts.id'))
    task_id: Mapped[str | None] = mapped_column(ForeignKey('reply_tasks.id'))
    autonomous_scene: Mapped[str | None]
    operation: Mapped[str]
    model_id: Mapped[str]
    price: Mapped[dict] = mapped_column(JSON)
    usage: Mapped[dict | None] = mapped_column(JSON)
    estimated_cost: Mapped[str | None]
    status: Mapped[str]
    created_at: Mapped[str]
