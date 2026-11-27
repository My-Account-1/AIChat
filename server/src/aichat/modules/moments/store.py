"""统一保存动态、点赞、评论和用户侧同步投影。"""

from contextlib import contextmanager
from datetime import UTC, datetime

from sqlalchemy import select, update
from sqlalchemy.orm import Session

from aichat.contract import MOMENT_AUDIENCE_LIMIT, MOMENT_IMAGE_LIMIT, MOMENT_TEXT_LIMIT, SyncKind
from aichat.modules.accounts import AccountError
from aichat.modules.media.assets import asset_payload, resolve_asset
from aichat.modules.moments.access import can_read, freeze_on_loss, reach, records
from aichat.modules.sync import current_projection, emit
from aichat.storage.database import Database
from aichat.storage.media import Asset
from aichat.storage.moments import MomentEvent, MomentLike, MomentRecord
from aichat.storage.tables import OPEN_REPLY_STATES, Account, ReplyTask, Role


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


def _post(*, session: Session, account_id: str, post_id: str) -> MomentRecord:
    post = session.scalar(statement = select(MomentRecord).where(
        MomentRecord.id == post_id, MomentRecord.account_id == account_id, MomentRecord.post_id.is_(None),
    ))
    if post is None:
        raise AccountError(message = '动态不存在', status = 404)
    return post


def _comments(*, session: Session, account_id: str, post_id: str, hidden: set[str]) -> list[MomentRecord]:
    visible = set()
    result = []
    for row in session.scalars(statement = select(MomentRecord).where(
        MomentRecord.post_id == post_id,
        MomentRecord.account_id == account_id,
    ).order_by(MomentRecord.seq)):
        if row.author_id in hidden or (row.reply_to_comment_id and row.reply_to_comment_id not in visible):
            continue
        visible.add(row.id)
        result.append(row)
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
    """当前互动和投影在写事务执行，历史访问由记忆 Module 管理。"""

    def __init__(self, *, database: Database):
        self.database = database

    def _payload(self, *, session: Session, post: MomentRecord, hidden: set[str]) -> dict:
        accounts = session.get(entity = Account, ident = post.account_id)
        actors = {
            role.id: role.config['nickname']
            for role in session.scalars(statement = select(Role).where(Role.account_id == post.account_id))
        } | {accounts.id: accounts.nickname}
        likes = [
            {'id': person, 'name': actors[person]}
            for person in session.scalars(statement = select(MomentLike.author_id)
                .where(MomentLike.post_id == post.id).order_by(MomentLike.author_id))
            if person not in hidden
        ]
        return record_payload(row = post) | {
            'images': [asset_payload(session.get(entity = Asset, ident = image)) for image in post.images],
            'audience': post.audience if post.author_id == post.account_id else None,
            'likes': likes,
            'like_count': len(likes),
            'liked': any(like['id'] == post.account_id for like in likes),
            'comments': [record_payload(row = item) for item in _comments(
                session = session, account_id = post.account_id, post_id = post.id, hidden = hidden,
            )],
        }

    def _hidden(self, *, session: Session, account_id: str) -> set[str]:
        return set(session.scalars(statement = select(Role.id).where(
            Role.account_id == account_id, Role.state != 'active',
        )))

    def _sync(self, *, session: Session, post: MomentRecord) -> dict | None:
        hidden = self._hidden(session = session, account_id = post.account_id)
        if post.author_id in hidden:
            return None
        session.flush()
        value = self._payload(session = session, post = post, hidden = hidden)
        return emit(session = session, account_id = post.account_id, kind = 'moment.upsert', entity_id = post.id, payload = value)

    def _confirmed(self, *, session: Session, post: MomentRecord) -> dict:
        """资料回执及重复请求使用同一份已提交的动态版本。"""
        return current_projection(
            session = session, account_id = post.account_id, kind = SyncKind.MOMENT, entity_id = post.id,
        )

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
        for post in _affected(session = session, account_id = role.account_id, role_id = role.id):
            if self._sync(session = session, post = post) is None and post.author_id == role.id and previous == 'active':
                emit(session = session, account_id = role.account_id,
                    kind = 'moment.hidden', entity_id = post.id, payload = {'id': post.id})

    def feed(self, *, account_id: str, before: int | None = None, limit: int = 30) -> dict:
        with self.database.session() as session:
            statement = records(session = session, account_id = account_id, viewer_id = account_id, history = False)
            statement = statement.where(MomentRecord.post_id.is_(None))
            if before is not None:
                statement = statement.where(MomentRecord.seq < before)
            items = list(session.scalars(statement = statement.order_by(MomentRecord.seq.desc()).limit(limit + 1)))
            hidden = self._hidden(session = session, account_id = account_id)
            return {
                'posts': [self._payload(session = session, post = item, hidden = hidden) for item in items[:limit]],
                'next_before': items[limit - 1].seq if len(items) > limit else None,
            }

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
        if audience is not None and (actor_id != account_id or set(audience) - (graph[account_id] - {account_id})):
            raise self._publish_rejected(message = '部分角色已不是有效好友')
        profile = session.get(entity = Account, ident = account_id)
        name = profile.nickname if actor_id == account_id else session.get(entity = Role, ident = actor_id).config['nickname']
        post = MomentRecord(
            id = post_id, account_id = account_id, author_id = actor_id, author_name = name,
            text = text, audience = audience, images = images, task_id = task_id,
            created_at = datetime.now(tz = UTC).isoformat(),
        )
        session.add(instance = post)
        session.flush()
        self._sync(session = session, post = post)
        return post

    @staticmethod
    def _publish_rejected(*, message: str, status: int = 400) -> AccountError:
        return AccountError(message = message, status = status, code = 'moment_publish_rejected')

    def visible_post(self, *, session: Session, account_id: str, actor_id: str, post_id: str) -> MomentRecord:
        post = _post(session = session, account_id = account_id, post_id = post_id)
        graph = reach(session = session, account_id = account_id)
        if not can_read(post = post, viewer_id = actor_id, graph = graph):
            raise AccountError(message = '动态不存在', status = 404)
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
        self._sync(session = session, post = post)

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
        if reply_to:
            hidden = self._hidden(session = session, account_id = account_id) if actor_id == account_id else set()
            matched = next((row for row in _comments(session = session, account_id = account_id, post_id = post.id, hidden = hidden)
                            if row.id == reply_to), None)
            if matched is None:
                raise AccountError(message = '回复的评论已不可见', status = 404)
            targets.add(matched.author_id)
        name = session.get(entity = Account, ident = account_id).nickname if actor_id == account_id \
            else session.get(entity = Role, ident = actor_id).config['nickname']
        row = MomentRecord(
            id = comment_id, account_id = account_id, author_id = actor_id, author_name = name,
            post_id = post.id, text = text, reply_to_comment_id = reply_to, mentions = mentions, task_id = task_id,
            created_at = datetime.now(tz = UTC).isoformat(),
        )
        session.add(instance = row)
        session.flush()
        for target in targets - {actor_id, account_id}:
            if can_read(post = post, viewer_id = target, graph = graph):
                session.add(instance = MomentEvent(role_id = target, comment_id = row.id, user_input = actor_id == account_id))
        self._sync(session = session, post = post)
        return row

    def user_publish(self, *, account_id: str, **values) -> dict:
        with self.database.session(write = True) as session:
            post = self.publish(session = session, account_id = account_id, actor_id = account_id, **values)
            return self._confirmed(session = session, post = post)

    def user_like(self, *, account_id: str, post_id: str, liked: bool) -> dict:
        with self.database.session(write = True) as session:
            post = self.visible_post(session = session, account_id = account_id, actor_id = account_id, post_id = post_id)
            self.like(session = session, post = post, actor_id = account_id, liked = liked)
            return self._confirmed(session = session, post = post)

    def user_comment(self, *, account_id: str, post_id: str, **values) -> dict:
        with self.database.session(write = True) as session:
            post = self.visible_post(session = session, account_id = account_id, actor_id = account_id, post_id = post_id)
            row = self.comment(session = session, post = post, actor_id = account_id, **values)
            return record_payload(row = row) | {'post': self._confirmed(session = session, post = post)}
