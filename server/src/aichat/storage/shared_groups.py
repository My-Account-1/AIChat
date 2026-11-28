"""真人共享群及成员的历史截止位置。"""

from collections.abc import Iterable

from sqlalchemy import JSON, ForeignKey, select
from sqlalchemy.orm import Mapped, Session, mapped_column, relationship

from aichat.storage.groups import GroupRoom
from aichat.storage.tables import Base


class SharedRoom(Base):
    """共享群的身份和模式在转让或只剩一人时仍保留。"""

    __tablename__ = 'shared_rooms'
    id: Mapped[str] = mapped_column(ForeignKey('groups.id'), primary_key = True)
    group: Mapped[GroupRoom] = relationship(lazy = 'joined')
    creator_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    owner_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    revision: Mapped[int] = mapped_column(default = 0)
    confirmation_id: Mapped[str | None]
    confirmation_after: Mapped[float | None]


class SharedMember(Base):
    """退出时冻结截止位置和界面资料，重入开启新的成员代次。"""

    __tablename__ = 'shared_members'
    group_id: Mapped[str] = mapped_column(ForeignKey('shared_rooms.id'), primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'), primary_key = True, index = True)
    membership_id: Mapped[str]
    joined_seq: Mapped[int]
    cutoff: Mapped[int | None]
    read_seq: Mapped[int]
    unread: Mapped[int] = mapped_column(default = 0)
    nickname: Mapped[str] = mapped_column(default = '')
    archive: Mapped[dict | None] = mapped_column(JSON, nullable = True)


class SharedInvitation(Base):
    """记录一批邀请的稳定提交 ID。"""

    __tablename__ = 'shared_invitations'
    group_id: Mapped[str] = mapped_column(ForeignKey('shared_rooms.id'), primary_key = True)
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    invitees: Mapped[list[str]] = mapped_column(JSON)


class SharedAvatar(Base):
    """角色、预设和群名单引用同一份头像正文。"""

    __tablename__ = 'shared_avatars'
    id: Mapped[str] = mapped_column(primary_key = True)
    data: Mapped[str]


def avatar_contents(*, session: Session, ids: Iterable[str | None]) -> dict[str, str]:
    """按调用方已经筛好的引用读取正文，同一头像在本次响应中只返回一次。"""
    keys = {avatar_id for avatar_id in ids if avatar_id is not None}
    if not keys:
        return {}
    return dict(session.execute(statement = select(SharedAvatar.id, SharedAvatar.data).where(
        SharedAvatar.id.in_(keys),
    )).tuples().all())


class SharedRosterSnapshot(Base):
    """同一次退出或解散的群名单可由多个历史入口引用。"""

    __tablename__ = 'shared_roster_snapshots'
    id: Mapped[str] = mapped_column(primary_key = True)
    members: Mapped[list[dict]] = mapped_column(JSON)
