"""真人好友关系、申请回执和各方的私聊状态。"""

from sqlalchemy import ForeignKey, UniqueConstraint
from sqlalchemy.orm import Mapped, mapped_column

from aichat.storage.tables import Base


class DirectContact(Base):
    """一对账号共享一个关系 ID，并在首次同意后以该 ID 建立私聊。"""

    __tablename__ = 'direct_contacts'
    __table_args__ = (UniqueConstraint('first_id', 'second_id'),)
    id: Mapped[str] = mapped_column(primary_key = True)
    first_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    second_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    pending_id: Mapped[str | None]
    accepted_id: Mapped[str | None]
    active: Mapped[bool] = mapped_column(default = False)
    revision: Mapped[int] = mapped_column(default = 0)
    added_at: Mapped[str | None]

    def other(self, *, account_id: str) -> str:
        return self.second_id if account_id == self.first_id else self.first_id


class DirectMember(Base):
    """各方独立保存停用、入口可见性、备注和已读进度。"""

    __tablename__ = 'direct_members'
    contact_id: Mapped[str] = mapped_column(ForeignKey('direct_contacts.id'), primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'), primary_key = True, index = True)
    stopped: Mapped[bool] = mapped_column(default = False)
    hidden: Mapped[bool] = mapped_column(default = True)
    remark: Mapped[str] = mapped_column(default = '')
    read_seq: Mapped[int] = mapped_column(default = 0)


class ContactRequest(Base):
    """保存提交身份，使延迟重试仍关联原申请。"""

    __tablename__ = 'contact_requests'
    id: Mapped[str] = mapped_column(primary_key = True)
    contact_id: Mapped[str] = mapped_column(ForeignKey('direct_contacts.id'))
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
