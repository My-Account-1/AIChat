"""群输入保留独立的普通参与资格和明确触发资格。"""

from sqlalchemy import case, select
from sqlalchemy.orm import Session

from aichat.storage.groups import GroupInput
from aichat.storage.tables import Message

DIRECT = 10
EXPLICIT_ONLY = 4
USER_DIRECT = 0
ROLE_DIRECT = 1


def inbox(*, group_id: str, role_id: str):
    """读取角色尚未消费的群输入。"""
    return select(Message).join(GroupInput, GroupInput.message_id == Message.id).where(
        GroupInput.group_id == group_id,
        GroupInput.role_id == role_id,
        GroupInput.handled_by.is_(None),
    )


def input_rank():
    """明确指向优先，普通参与沿用抽样时的次序。"""
    return case(
        (GroupInput.priority >= DIRECT, case((Message.sender_kind == 'user', USER_DIRECT), else_ = ROLE_DIRECT)),
        else_ = GroupInput.priority,
    )


def reply_order(*, priority_after: int | None):
    """重组时先给触发重组的明确输入预留上下文。"""
    rank = input_rank()
    order = (case((rank == USER_DIRECT, 0), (Message.sender_kind == 'user', 1), else_ = 2), rank)
    if priority_after is None:
        return order
    return (case(((Message.seq > priority_after) & (GroupInput.priority >= DIRECT), 0), else_ = 1), *order)


def revoke_direct_inputs(*, session: Session, group_id: str, role_id: str, creator_id: str) -> None:
    """他人明确指向撤销后，保留独立取得的普通输入和创建者输入。"""
    rows = session.scalars(
        statement = select(GroupInput).join(Message, Message.id == GroupInput.message_id).where(
            GroupInput.group_id == group_id,
            GroupInput.role_id == role_id,
            GroupInput.handled_by.is_(None),
            GroupInput.priority >= DIRECT,
            Message.sender_id != creator_id,
        ),
    )
    for row in rows:
        ordinary = row.priority - DIRECT
        if ordinary == EXPLICIT_ONLY:
            session.delete(instance = row)
        else:
            row.priority = ordinary
    session.flush()
