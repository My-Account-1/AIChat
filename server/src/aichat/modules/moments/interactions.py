"""面向账号的评论可见范围与点赞读取。"""

from collections import defaultdict

from sqlalchemy import case, func, select
from sqlalchemy.orm import Session, aliased

from aichat.storage.moments import MomentLike, MomentRecord
from aichat.storage.tables import Account, Role

LIKE_PREVIEW_SIZE = 8
LIKE_PAGE_LIMIT = 30
COMMENT_PAGE_LIMIT = 20


def hidden_roles(*, session: Session, account_id: str) -> set[str]:
    return set(session.scalars(statement = select(Role.id).where(
        Role.account_id == account_id,
        Role.state != 'active',
    )))


def visible_comments(*, account_id: str, post_ids: set[str], hidden: set[str]):
    """从隐藏作者的评论出发沿回复边剔除分支，正文只随查询结果读取。"""
    query = select(MomentRecord).where(
        MomentRecord.account_id == account_id,
        MomentRecord.post_id.in_(post_ids),
    )
    if not hidden:
        return query
    blocked = select(MomentRecord.id).where(
        MomentRecord.account_id == account_id,
        MomentRecord.post_id.in_(post_ids),
        MomentRecord.author_id.in_(hidden),
    ).cte(name = 'blocked_comments', recursive = True)
    child = aliased(MomentRecord)
    blocked = blocked.union(
        select(child.id).join(blocked, child.reply_to_comment_id == blocked.c.id),
    )
    return query.where(MomentRecord.id.not_in(select(blocked.c.id)))


def posts_with_comments(
    *, session: Session, account_id: str, post_ids: set[str], hidden: set[str],
) -> set[str]:
    """按帖查到第一条可见评论即可，不读取正文。"""
    post = aliased(MomentRecord)
    comments = visible_comments(account_id = account_id, post_ids = post_ids, hidden = hidden)
    has_comment = comments.where(MomentRecord.post_id == post.id).with_only_columns(MomentRecord.id).exists()
    return set(session.scalars(statement = select(post.id).where(post.id.in_(post_ids), has_comment)))


def _author_names(*, session: Session, account_id: str, author_ids: set[str]) -> dict[str, str]:
    names = dict(session.execute(statement = select(
        Role.id,
        Role.config['nickname'].as_string(),
    ).where(Role.account_id == account_id, Role.id.in_(author_ids))).all())
    if account_id in author_ids:
        names[account_id] = session.get(entity = Account, ident = account_id).nickname
    return names


def empty_like_summary(*, cursor: int) -> dict:
    return {'likes': [], 'like_count': 0, 'liked': False, 'like_cursor': cursor}


def like_summaries(
    *, session: Session, account_id: str, post_cursors: dict[str, int], hidden: set[str],
) -> dict[str, dict]:
    """同一次查询取得人数、本人状态和有界名单预览。"""
    ranked = select(
        MomentLike.post_id,
        MomentLike.author_id,
        func.count().over(partition_by = MomentLike.post_id).label('total'),
        func.max(case((MomentLike.author_id == account_id, 1), else_ = 0))
        .over(partition_by = MomentLike.post_id).label('own'),
        func.row_number().over(partition_by = MomentLike.post_id, order_by = MomentLike.author_id).label('rank'),
    ).where(
        MomentLike.post_id.in_(post_cursors.keys()),
        MomentLike.author_id.not_in(hidden),
    ).subquery()
    rows = session.execute(statement = select(
        ranked.c.post_id, ranked.c.author_id, ranked.c.total, ranked.c.own,
    ).where(ranked.c.rank <= LIKE_PREVIEW_SIZE).order_by(ranked.c.post_id, ranked.c.rank)).all()
    names = _author_names(
        session = session, account_id = account_id, author_ids = {author_id for _, author_id, _, _ in rows},
    )
    summaries = {
        post_id: empty_like_summary(cursor = cursor)
        for post_id, cursor in post_cursors.items()
    }
    for post_id, author_id, total, own in rows:
        summary = summaries[post_id]
        summary['likes'].append({'id': author_id, 'name': names[author_id]})
        summary['like_count'] = total
        summary['liked'] = bool(own)
    return summaries


def like_page(
    *, session: Session, post: MomentRecord, after: str | None, limit: int, hidden: set[str],
) -> dict:
    """选择当前名单中位于上页之后的成员，页版本由同一事务的帖子记录提供。"""
    query = select(MomentLike.author_id).where(
        MomentLike.post_id == post.id,
        MomentLike.author_id.not_in(hidden),
    )
    if after is not None:
        query = query.where(MomentLike.author_id > after)
    authors = list(session.scalars(statement = query.order_by(MomentLike.author_id).limit(limit + 1)))
    selected = authors[:limit]
    names = _author_names(session = session, account_id = post.account_id, author_ids = set(selected))
    return {
        'likes': [{'id': author_id, 'name': names[author_id]} for author_id in selected],
        'next_after': selected[-1] if len(authors) > limit else None,
        'like_cursor': post.like_cursor,
    }
