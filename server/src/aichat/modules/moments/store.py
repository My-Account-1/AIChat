"""保存动态与互动，按账号分页读取并同步单次变化。"""

from contextlib import contextmanager
from datetime import UTC, datetime

from sqlalchemy import select, update
from sqlalchemy.orm import Session, aliased

from aichat.contract import MOMENT_AUDIENCE_LIMIT, MOMENT_IMAGE_LIMIT, MOMENT_TEXT_LIMIT, SyncKind
from aichat.modules.accounts import AccountError
from aichat.modules.media.assets import asset_payload, resolve_asset
from aichat.modules.moments.access import can_read, freeze_on_loss, reach, records
from aichat.modules.moments.interactions import (
    COMMENT_PAGE_LIMIT, LIKE_PAGE_LIMIT, empty_like_summary, hidden_roles, like_page, like_summaries,
    posts_with_comments, visible_comments,
)
from aichat.modules.sync import emit, sync_cursor
from aichat.storage.database import Database
from aichat.storage.media import Asset
from aichat.storage.moments import MomentEvent, MomentLike, MomentRecord
from aichat.storage.tables import OPEN_REPLY_STATES, Account, ReplyTask, Role, SyncEvent


def record_payload(*, row: MomentRecord, revoked: bool = False) -> dict:
    return {
        'id': row.id,
        'seq': row.seq,
        'author_id': row.author_id,
        'author_name': row.author_name,
        'author_revoked': revoked,
        'created_at': row.created_at,
        'text': row.text,
        'post_id': row.post_id,
        'reply_to_comment_id': row.reply_to_comment_id,
        'mentioned_ids': row.mentions,
    }


def _comment_payload(
    *, row: MomentRecord, reply_to_author_id: str | None, reply_to_author_name: str | None,
) -> dict:
    """分页与同步随评论提供回复目标的身份，客户端可独立显示任一页。"""
    return record_payload(row = row) | {
        'reply_to_author_id': reply_to_author_id,
        'reply_to_author_name': reply_to_author_name,
    }


def _post(*, session: Session, account_id: str, post_id: str) -> MomentRecord:
    post = session.scalar(statement = select(MomentRecord).where(
        MomentRecord.id == post_id, MomentRecord.account_id == account_id, MomentRecord.post_id.is_(None),
    ))
    if post is None:
        raise AccountError(message = '动态不存在', status = 404, code = 'moment_not_visible')
    return post


def visible_moment_events(
    *, session: Session, account_id: str, events: list[SyncEvent],
) -> dict[int, dict]:
    """以补收时的可见性过滤普通互动，并把关系变化变成可重建的帖子标记。"""
    hidden = hidden_roles(session = session, account_id = account_id)
    post_ids = {event.entity_id for event in events}
    visible_posts = dict(session.execute(statement = select(MomentRecord.id, MomentRecord.like_cursor).where(
        MomentRecord.account_id == account_id,
        MomentRecord.id.in_(post_ids),
        MomentRecord.post_id.is_(None),
        MomentRecord.author_id.not_in(hidden),
    )).all())
    comment_events = [
        event
        for event in events if event.kind == SyncKind.MOMENT_COMMENT and event.entity_id in visible_posts
    ]
    visible_comment_ids = set()
    if comment_events:
        comments = visible_comments(
            account_id = account_id,
            post_ids = {event.entity_id for event in comment_events},
            hidden = hidden,
        )
        visible_comment_ids.update(session.scalars(statement = comments.with_only_columns(MomentRecord.id).where(
            MomentRecord.id.in_({event.payload['id'] for event in comment_events}),
        )))
    latest_likes = {
        event.entity_id: event.seq
        for event in events if event.kind == SyncKind.MOMENT_LIKE and event.entity_id in visible_posts
    }
    summaries = like_summaries(
        session = session,
        account_id = account_id,
        post_cursors = {post_id: visible_posts[post_id] for post_id in latest_likes},
        hidden = hidden,
    ) if latest_likes else {}
    result = {}
    for event in events:
        payload = event.payload
        visible = event.entity_id in visible_posts
        if event.kind == SyncKind.MOMENT_VISIBILITY:
            result[event.seq] = payload | {'visible': visible}
        elif event.kind == SyncKind.MOMENT_LIKE:
            if latest_likes.get(event.entity_id) == event.seq:
                result[event.seq] = {'post_id': event.entity_id} | summaries[event.entity_id]
        elif visible and (event.kind == SyncKind.MOMENT_PUBLISHED or payload['id'] in visible_comment_ids):
            result[event.seq] = payload
    return result


def _affected(*, session: Session, account_id: str, role_id: str):
    rows = select(MomentRecord).where(
        MomentRecord.account_id == account_id,
        MomentRecord.post_id.is_(None),
    )
    authored_comment = select(MomentRecord.post_id).where(
        MomentRecord.account_id == account_id,
        MomentRecord.author_id == role_id,
        MomentRecord.post_id.is_not(None),
    )
    liked = select(MomentLike.post_id).where(MomentLike.author_id == role_id)
    return list(session.scalars(statement = rows.where(
        (MomentRecord.author_id == role_id) | MomentRecord.id.in_(authored_comment) | MomentRecord.id.in_(liked),
    )))


class Moments:
    """互动与同步事件同时提交，浏览列表按原帖顺序分页。"""

    def __init__(self, *, database: Database):
        self.database = database

    @staticmethod
    def _post_payload(
        *, post: MomentRecord, images: list[dict], likes: dict, has_comments: bool,
    ) -> dict:
        return record_payload(row = post) | {
            'images': images,
            'audience': post.audience if post.author_id == post.account_id else None,
            'has_comments': has_comments,
        } | likes

    def _payloads(self, *, session: Session, account_id: str, posts: list[MomentRecord]) -> list[dict]:
        """为本页动态批量读取附件和互动摘要，评论正文由独立页提供。"""
        if not posts:
            return []
        post_cursors = {post.id: post.like_cursor for post in posts}
        hidden = hidden_roles(session = session, account_id = account_id)
        assets = {
            asset.id: asset_payload(asset)
            for asset in session.scalars(statement = select(Asset).where(
                Asset.id.in_({image for post in posts for image in post.images}),
            ))
        }
        likes = like_summaries(
            session = session, account_id = account_id, post_cursors = post_cursors, hidden = hidden,
        )
        commented = posts_with_comments(
            session = session, account_id = account_id, post_ids = set(post_cursors), hidden = hidden,
        )
        return [
            self._post_payload(
                post = post,
                images = [assets[image] for image in post.images],
                likes = likes[post.id],
                has_comments = post.id in commented,
            )
            for post in posts
        ]

    @staticmethod
    def _receipt(*, post: MomentRecord) -> dict:
        return {'id': post.id, 'author_id': post.author_id}

    @staticmethod
    def _author_name(*, session: Session, account_id: str, actor_id: str) -> str:
        if actor_id == account_id:
            return session.get(entity = Account, ident = account_id).nickname
        return session.get(entity = Role, ident = actor_id).config['nickname']

    @staticmethod
    def _advance_like_cursors(*, session: Session, account_id: str, posts: list[MomentRecord]) -> None:
        """点赞名单版本取本次已分配的账号事件位置，独立于事件保留周期。"""
        session.flush()
        cursor = sync_cursor(session = session, account_id = account_id)
        for post in posts:
            post.like_cursor = cursor

    @contextmanager
    def role_change(self, *, session: Session, role: Role):
        """联系状态改变时同时提交冻结范围和受影响的用户投影。"""
        previous = role.state
        with freeze_on_loss(session = session, account_id = role.account_id):
            yield
        if previous == role.state:
            return
        if role.state == 'revoked':
            session.execute(statement = update(ReplyTask).where(
                ReplyTask.role_id == role.id,
                ReplyTask.scene == 'moments',
                ReplyTask.status.in_(OPEN_REPLY_STATES),
            ).values(status = 'paused'))
        if (previous == 'active') != (role.state == 'active'):
            affected = _affected(session = session, account_id = role.account_id, role_id = role.id)
            for post in affected:
                emit(
                    session = session,
                    account_id = role.account_id,
                    kind = SyncKind.MOMENT_VISIBILITY,
                    entity_id = post.id,
                    payload = {'post_id': post.id, 'post_seq': post.seq},
                )
            if affected:
                self._advance_like_cursors(session = session, account_id = role.account_id, posts = affected)

    def feed(self, *, account_id: str, before: int | None = None, limit: int = 30) -> dict:
        with self.database.session() as session:
            statement = records(session = session, account_id = account_id, viewer_id = account_id, history = False)
            statement = statement.where(MomentRecord.post_id.is_(None))
            if before is not None:
                statement = statement.where(MomentRecord.seq < before)
            items = list(session.scalars(statement = statement.order_by(MomentRecord.seq.desc()).limit(limit + 1)))
            return {
                'posts': self._payloads(session = session, account_id = account_id, posts = items[:limit]),
                'next_before': items[limit - 1].seq if len(items) > limit else None,
                'cursor': sync_cursor(session = session, account_id = account_id),
            }

    def detail(self, *, account_id: str, post_id: str) -> dict:
        """按当前访问范围读取一个动态，连同这一读取事务的同步位置返回。"""
        with self.database.session() as session:
            post = self.visible_post(session = session, account_id = account_id, actor_id = account_id, post_id = post_id)
            return {
                'post': self._payloads(session = session, account_id = account_id, posts = [post])[0],
                'cursor': sync_cursor(session = session, account_id = account_id),
            }

    def comments(
        self, *, account_id: str, post_id: str, after: int | None = None, limit: int = COMMENT_PAGE_LIMIT,
    ) -> dict:
        """按评论序号读取可见讨论，同事务返回账号同步位置。"""
        with self.database.session() as session:
            self.visible_post(session = session, account_id = account_id, actor_id = account_id, post_id = post_id)
            hidden = hidden_roles(session = session, account_id = account_id)
            parent = aliased(MomentRecord)
            query = visible_comments(account_id = account_id, post_ids = {post_id}, hidden = hidden)
            query = query.add_columns(parent.author_id, parent.author_name).outerjoin(
                parent, parent.id == MomentRecord.reply_to_comment_id,
            )
            if after is not None:
                query = query.where(MomentRecord.seq > after)
            rows = session.execute(statement = query.order_by(MomentRecord.seq).limit(limit + 1)).all()
            return {
                'comments': [
                    _comment_payload(row = row, reply_to_author_id = author_id, reply_to_author_name = author_name)
                    for row, author_id, author_name in rows[:limit]
                ],
                'next_after': rows[limit - 1][0].seq if len(rows) > limit else None,
                'cursor': sync_cursor(session = session, account_id = account_id),
            }

    def likes(
        self, *, account_id: str, post_id: str, after: str | None = None, limit: int = LIKE_PAGE_LIMIT,
    ) -> dict:
        """分页查看同一名单版本下的可见点赞。"""
        with self.database.session() as session:
            post = self.visible_post(session = session, account_id = account_id, actor_id = account_id, post_id = post_id)
            return like_page(
                session = session,
                post = post,
                after = after,
                limit = limit,
                hidden = hidden_roles(session = session, account_id = account_id),
            )

    def publication(self, *, account_id: str, post_id: str) -> dict:
        """确认本人原帖已经提交，供发布回执丢失或同步游标过期后对账。"""
        with self.database.session() as session:
            post = _post(session = session, account_id = account_id, post_id = post_id)
            if post.author_id != account_id:
                raise AccountError(message = '动态不存在', status = 404, code = 'moment_not_visible')
            return self._receipt(post = post)

    def publish(
        self, *, session: Session, account_id: str, actor_id: str, post_id: str, text: str,
        images: list[str], audience: list[str] | None, task_id: str | None = None,
    ) -> MomentRecord:
        """同一内容重试返回既有发布结果，新帖按当前资格和限制校验。"""
        text = text.strip()
        image_count = len(images)
        images = list(dict.fromkeys(images))
        graph = reach(session = session, account_id = account_id)
        if actor_id not in graph:
            raise AccountError(message = '该角色已注销', status = 410)
        # 回执优先于当前发布资格，丢失回执的原样重试仍可确认既有记录。
        duplicate = session.scalar(statement = select(MomentRecord).where(MomentRecord.id == post_id))
        if duplicate is not None:
            if (duplicate.account_id, duplicate.author_id, duplicate.post_id, duplicate.text, duplicate.images, duplicate.audience) != (
                account_id, actor_id, None, text, images, audience,
            ):
                raise AccountError(message = '发布重试内容不一致', status = 409)
            return duplicate
        if len(text) > MOMENT_TEXT_LIMIT:
            raise self._publish_rejected(message = f'正文最多 {MOMENT_TEXT_LIMIT} 字', status = 422)
        if image_count > MOMENT_IMAGE_LIMIT:
            raise self._publish_rejected(message = f'最多添加 {MOMENT_IMAGE_LIMIT} 张图片', status = 422)
        if audience is not None and not 1 <= len(audience) <= MOMENT_AUDIENCE_LIMIT:
            raise self._publish_rejected(message = f'请选择 1 至 {MOMENT_AUDIENCE_LIMIT} 位好友', status = 422)
        if not text and not images:
            raise self._publish_rejected(message = '请输入内容或添加图片')
        attachments = []
        for ident in images:
            asset = resolve_asset(
                session = session,
                database = self.database,
                account_id = account_id,
                asset_id = ident,
                unavailable_code = 'moment_asset_unavailable',
            )
            if asset.kind != 'image':
                raise self._publish_rejected(message = '朋友圈附件需为图片')
            attachments.append(asset_payload(asset))
        if audience is not None and (actor_id != account_id or set(audience) - (graph[account_id] - {account_id})):
            raise self._publish_rejected(message = '部分角色已不是有效好友')
        post = MomentRecord(
            id = post_id, account_id = account_id, author_id = actor_id,
            author_name = self._author_name(session = session, account_id = account_id, actor_id = actor_id),
            text = text, audience = audience, images = images, task_id = task_id,
            created_at = datetime.now(tz = UTC).isoformat(),
        )
        session.add(instance = post)
        session.flush()
        emit(
            session = session,
            account_id = account_id,
            kind = SyncKind.MOMENT_PUBLISHED,
            entity_id = post.id,
            payload = self._post_payload(
                post = post,
                images = attachments,
                likes = empty_like_summary(cursor = post.like_cursor),
                has_comments = False,
            ),
        )
        return post

    @staticmethod
    def _publish_rejected(*, message: str, status: int = 400) -> AccountError:
        return AccountError(message = message, status = status, code = 'moment_publish_rejected')

    def visible_post(self, *, session: Session, account_id: str, actor_id: str, post_id: str) -> MomentRecord:
        post = _post(session = session, account_id = account_id, post_id = post_id)
        graph = reach(session = session, account_id = account_id)
        if not can_read(post = post, viewer_id = actor_id, graph = graph):
            raise AccountError(message = '动态不存在', status = 404, code = 'moment_not_visible')
        return post

    def mentionable(self, *, account_id: str, post_id: str) -> list[str]:
        """从当前好友中选择能接收这条动态评论的角色。"""
        with self.database.session() as session:
            post = _post(session = session, account_id = account_id, post_id = post_id)
            graph = reach(session = session, account_id = account_id)
            if not can_read(post = post, viewer_id = account_id, graph = graph):
                raise AccountError(message = '动态不存在', status = 404)
            return sorted(
                role_id for role_id in graph[account_id] - {account_id}
                if can_read(post = post, viewer_id = role_id, graph = graph)
            )

    def like(self, *, session: Session, post: MomentRecord, actor_id: str, liked: bool) -> None:
        """写入显式点赞状态，重复请求保持最终结果一致。"""
        existing = session.get(entity = MomentLike, ident = (post.id, actor_id))
        if liked == (existing is not None):
            return
        if liked:
            session.add(instance = MomentLike(post_id = post.id, author_id = actor_id))
        else:
            session.delete(instance = existing)
        emit(
            session = session,
            account_id = post.account_id,
            kind = SyncKind.MOMENT_LIKE,
            entity_id = post.id,
            payload = {},
        )
        self._advance_like_cursors(session = session, account_id = post.account_id, posts = [post])

    def comment(
        self, *, session: Session, post: MomentRecord, actor_id: str, text: str,
        comment_id: str, reply_to: str | None, mentions: list[str], task_id: str | None = None,
    ) -> MomentRecord:
        """回复绑定具体评论，触发候选必须能访问原动态。"""
        account_id = post.account_id
        duplicate = session.scalar(statement = select(MomentRecord).where(MomentRecord.id == comment_id))
        if duplicate is not None and (
            duplicate.account_id, duplicate.author_id, duplicate.post_id, duplicate.text,
            duplicate.reply_to_comment_id, duplicate.mentions,
        ) == (account_id, actor_id, post.id, text, reply_to, mentions):
            return duplicate
        graph = reach(session = session, account_id = account_id)
        if set(mentions) - (graph.keys() - {account_id}):
            raise AccountError(message = '提及的角色不存在')
        if duplicate is not None:
            raise AccountError(message = '评论重试内容不一致', status = 409)
        explicit = set(mentions) & graph[account_id] if actor_id == account_id else set(mentions)
        targets = {post.author_id, *explicit}
        reply_author_id = reply_author_name = None
        if reply_to:
            hidden = hidden_roles(session = session, account_id = account_id) if actor_id == account_id else set()
            query = visible_comments(account_id = account_id, post_ids = {post.id}, hidden = hidden)
            matched = session.execute(statement = query.with_only_columns(
                MomentRecord.author_id, MomentRecord.author_name,
            ).where(MomentRecord.id == reply_to)).one_or_none()
            if matched is None:
                raise AccountError(message = '回复的评论已不可见', status = 404)
            reply_author_id, reply_author_name = matched
            targets.add(reply_author_id)
        row = MomentRecord(
            id = comment_id, account_id = account_id, author_id = actor_id,
            author_name = self._author_name(session = session, account_id = account_id, actor_id = actor_id),
            post_id = post.id, text = text, reply_to_comment_id = reply_to, mentions = mentions, task_id = task_id,
            created_at = datetime.now(tz = UTC).isoformat(),
        )
        session.add(instance = row)
        session.flush()
        for target in targets - {actor_id, account_id}:
            if can_read(post = post, viewer_id = target, graph = graph):
                session.add(instance = MomentEvent(role_id = target, comment_id = row.id, user_input = actor_id == account_id))
        emit(
            session = session,
            account_id = account_id,
            kind = SyncKind.MOMENT_COMMENT,
            entity_id = post.id,
            payload = _comment_payload(
                row = row, reply_to_author_id = reply_author_id, reply_to_author_name = reply_author_name,
            ),
        )
        return row

    def user_publish(self, *, account_id: str, **values) -> dict:
        with self.database.session(write = True) as session:
            post = self.publish(session = session, account_id = account_id, actor_id = account_id, **values)
            return self._receipt(post = post)

    def user_like(self, *, account_id: str, post_id: str, liked: bool) -> dict:
        with self.database.session(write = True) as session:
            post = self.visible_post(session = session, account_id = account_id, actor_id = account_id, post_id = post_id)
            self.like(session = session, post = post, actor_id = account_id, liked = liked)
            summary = like_summaries(
                session = session,
                account_id = account_id,
                post_cursors = {post.id: post.like_cursor},
                hidden = hidden_roles(session = session, account_id = account_id),
            )[post.id]
            return {'post_id': post.id} | summary

    def user_comment(self, *, account_id: str, post_id: str, **values) -> dict:
        with self.database.session(write = True) as session:
            post = self.visible_post(session = session, account_id = account_id, actor_id = account_id, post_id = post_id)
            row = self.comment(session = session, post = post, actor_id = account_id, **values)
            return record_payload(row = row)
