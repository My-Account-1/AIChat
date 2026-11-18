"""群资料、成员历史与角色独立输入归属。"""

from sqlalchemy import ForeignKey, Index
from sqlalchemy.orm import Mapped, mapped_column

from aichat.storage.tables import Base


class GroupRoom(Base):
    """群生命周期独立于所有成员的私聊关系。"""

    __tablename__ = 'groups'
    id: Mapped[str] = mapped_column(ForeignKey('conversations.id'), primary_key = True)
    title: Mapped[str]
    created_at: Mapped[str]
    state: Mapped[str] = mapped_column(default = 'active')
    user_nickname: Mapped[str] = mapped_column(default = '')
    allow_autonomy: Mapped[bool] = mapped_column(default = True)
    routed_seq: Mapped[int] = mapped_column(default = 0)
    activity_after_seq: Mapped[int] = mapped_column(default = 0)
    confirmation_id: Mapped[str | None]
    confirmation_after: Mapped[float | None]


class GroupMember(Base):
    """离开后保留曾用群昵称与最后可读消息位置。"""

    __tablename__ = 'group_members'
    group_id: Mapped[str] = mapped_column(ForeignKey('groups.id'), primary_key = True)
    role_id: Mapped[str] = mapped_column(ForeignKey('roles.id'), primary_key = True, index = True)
    nickname: Mapped[str] = mapped_column(default = '')
    active: Mapped[bool] = mapped_column(default = True)
    history_until: Mapped[int | None]
    history_at: Mapped[str | None]
    joined_after: Mapped[int] = mapped_column(default = 0)
    last_spoke: Mapped[float] = mapped_column(default = 0)
    silent_until: Mapped[float] = mapped_column(default = 0)
    waiting: Mapped[bool] = mapped_column(default = False)


class GroupName(Base):
    """身份解析使用群昵称历史，消息自身仍保留发送时名称。"""

    __tablename__ = 'group_names'
    id: Mapped[int] = mapped_column(primary_key = True)
    group_id: Mapped[str] = mapped_column(ForeignKey('groups.id'), index = True)
    sender_id: Mapped[str]
    name: Mapped[str]
    recorded_at: Mapped[str]
    after_seq: Mapped[int]


class GroupBoundary(Base):
    """角色离开时封住最后一条可访问消息，后续片段从新位置开始。"""

    __tablename__ = 'group_boundaries'
    group_id: Mapped[str] = mapped_column(ForeignKey('groups.id'), primary_key = True)
    seq: Mapped[int] = mapped_column(primary_key = True)


class GroupInput(Base):
    """同一事件可以分别交给多个角色，进度互不覆盖。"""

    __tablename__ = 'group_inputs'
    __table_args__ = (Index('group_inputs_pending', 'group_id', 'role_id', 'handled_by'),)
    group_id: Mapped[str] = mapped_column(ForeignKey('groups.id'), primary_key = True)
    role_id: Mapped[str] = mapped_column(ForeignKey('roles.id'), primary_key = True)
    message_id: Mapped[str] = mapped_column(ForeignKey('messages.id'), primary_key = True)
    priority: Mapped[int]
    handled_by: Mapped[str | None]
