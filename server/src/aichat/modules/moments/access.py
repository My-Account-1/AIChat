"""朋友圈当前资格与冻结范围的统一查询。"""

from contextlib import contextmanager

from sqlalchemy import func, or_, select, update
from sqlalchemy.orm import Session, aliased

from aichat.modules.memory.scope import invalidate_memory
from aichat.storage.groups import GroupMember, GroupRoom
from aichat.storage.moments import MomentEvent, MomentRange, MomentRecord
from aichat.storage.tables import Role


def reach(*, session: Session, account_id: str) -> dict[str, set[str]]:
    """停用群仍提供共同关系，角色始终拥有自己的动态。"""
    roles = dict(session.execute(
        statement = select(Role.id, Role.state).where(Role.account_id == account_id),
    ).all())
    alive = {role for role, state in roles.items() if state != 'revoked'}
    active = {role for role, state in roles.items() if state == 'active'}
    graph = {role: {role} | ({account_id} if role in active else set()) for role in alive}
    graph[account_id] = active | {account_id}
    groups: dict[str, set[str]] = {}
    rows = session.execute(
        statement = select(GroupMember.group_id, GroupMember.role_id)
        .join(GroupRoom, GroupRoom.id == GroupMember.group_id)
        .join(Role, Role.id == GroupMember.role_id)
        .where(
            Role.account_id == account_id,
            GroupRoom.state != 'dissolved',
            GroupMember.active.is_(True),
        ),
    )
    for group, role in rows:
        if role in alive:
            groups.setdefault(group, set()).add(role)
    for members in groups.values():
        for role in members:
            graph[role].update(members)
    return graph


def can_read(*, post: MomentRecord, viewer_id: str, graph: dict[str, set[str]]) -> bool:
    """指定受众约束整个动态，作者仍有权查看自己的记录。"""
    return post.author_id in graph.get(viewer_id, ()) and (
        post.audience is None or viewer_id in post.audience or viewer_id == post.author_id
    )


def records(*, session: Session, account_id: str, viewer_id: str, history: bool):
    """过滤正式记录，当前访问和作者冻结截止使用同一受众判定。"""
    post = aliased(MomentRecord)
    now = reach(session = session, account_id = account_id).get(viewer_id, set())
    visible = post.author_id.in_(now)
    if history:
        saved = select(MomentRange.author_id).where(
            MomentRange.viewer_id == viewer_id,
            MomentRange.author_id == post.author_id,
            MomentRecord.seq <= MomentRange.through,
        ).correlate(post, MomentRecord).exists()
        visible = or_(visible, saved)
    audience = func.json_each(post.audience).table_valued('value')
    targeted = select(audience.c.value).where(audience.c.value == viewer_id).correlate(post).exists()
    return (
        select(MomentRecord)
        .join(post, post.id == func.coalesce(MomentRecord.post_id, MomentRecord.id))
        .where(
            MomentRecord.account_id == account_id,
            visible,
            or_(post.audience.is_(None), post.author_id == viewer_id, targeted),
        )
    )


@contextmanager
def freeze_on_loss(*, session: Session, account_id: str):
    """在关系事务中冻结原有范围，无需重写动态与索引。"""
    before = reach(session = session, account_id = account_id)
    yield
    session.flush()
    after = reach(session = session, account_id = account_id)
    for viewer, authors in after.items():
        if viewer != account_id and before.get(viewer, set()) != authors:
            invalidate_memory(session = session, role = session.get(entity = Role, ident = viewer))
    lost = [
        (viewer, author)
        for viewer, authors in after.items()
        if viewer != account_id
        for author in before.get(viewer, set()) - authors
    ]
    if lost:
        cutoff = session.scalar(statement = select(func.coalesce(func.max(MomentRecord.seq), 0)).where(
            MomentRecord.account_id == account_id,
        ))
        for viewer, author in lost:
            session.merge(instance = MomentRange(viewer_id = viewer, author_id = author, through = cutoff))
            authored_posts = select(MomentRecord.id).where(
                MomentRecord.account_id == account_id, MomentRecord.author_id == author,
                MomentRecord.post_id.is_(None),
            )
            conversation = select(MomentRecord.id).where(MomentRecord.post_id.in_(authored_posts))
            session.execute(statement = update(MomentEvent).where(
                MomentEvent.role_id == viewer, MomentEvent.handled.is_(False),
                MomentEvent.comment_id.in_(conversation),
            ).values(handled = True))
