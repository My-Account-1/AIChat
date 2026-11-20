"""聊天事实、会话投影和用户提交。"""

import time
from datetime import datetime, timezone
from uuid import uuid4

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.modules.activity.schedule import cancel_wakes
from aichat.modules.chat import history as chat_history
from aichat.modules.chat.access import (
    ChatAccess, direct_members, direct_state, message_audience, require_chat, shared_recipients, shared_roster,
)
from aichat.storage.contacts import DirectContact, DirectMember
from aichat.storage.database import Database
from aichat.modules.chat.messages import (
    Links,
    message_payload,
    message_payloads,
    read_links,
    reference_previews,
    save_links,
)
from aichat.modules.groups.relations import model_roster
from aichat.modules.media.assets import attached, resolve_asset
from aichat.storage.groups import GroupMember, GroupRoom
from aichat.storage.media import Asset, MessageAsset
from aichat.storage.shared_groups import SharedMember, SharedRoom
from aichat.modules.sync import emit
from aichat.storage.tables import (
    OPEN_REPLY_STATES,
    Account,
    Conversation,
    ConversationKind,
    Message,
    ReplyTask,
    Role,
)

def now_text() -> str:
    return datetime.now(tz = timezone.utc).isoformat()


def pending_messages(*, conversation_id: str):
    return select(Message).where(
        Message.conversation_id == conversation_id,
        Message.sender_kind == 'user',
        Message.handled_by.is_(None),
    )


class ChatStore:
    """接收用户消息，并在同一事务内发布记录及会话投影。"""

    def __init__(self, *, database: Database) -> None:
        self.database = database

    def _summary(
        self, *, session: Session, conversation: Conversation,
        member: DirectMember | SharedMember | None = None, state: str | None = None,
        created_at: str = '',
    ) -> dict:
        session.flush()
        room = (
            session.get(entity = GroupRoom, ident = conversation.id)
            if conversation.kind == ConversationKind.GROUP
            else None
        )
        role = session.get(entity = Role, ident = conversation.role_id) if conversation.role_id else None
        read_seq = member.read_seq if member else conversation.read_seq
        scope = ChatAccess(
            conversation = conversation, shared = member if isinstance(member, SharedMember) else None,
        ).records()
        last = session.scalar(statement = scope.order_by(Message.seq.desc()).limit(1))
        unread = session.scalar(
            statement = scope.with_only_columns(func.count())
            .where(
                Message.sender_id != member.account_id if member else Message.sender_kind == 'role',
                Message.seq > read_seq,
            )
        )
        value = self._summary_value(
            conversation = conversation, last = last, read_seq = read_seq, unread = unread,
            state = state if member else room.state if room else role.state,
            since = room.created_at if room else role.added_at if role else created_at,
        )
        if room is not None:
            value['reply_failures'] = self._failure_projection(
                failures = self._group_failures(session = session, group_id = room.id),
                account_id = conversation.account_id,
            )
        elif role is not None and conversation.failed_task_id is not None:
            task = session.get(entity = ReplyTask, ident = conversation.failed_task_id)
            value['reply_failures'] = self._failure_projection(
                failures = [(role.id, role.account_id, role.config['nickname'], task.error)],
                account_id = conversation.account_id,
            )
        return value

    def _summary_value(
        self, *, conversation: Conversation, last: Message | None, read_seq: int,
        unread: int, state: str, since: str,
    ) -> dict:
        preview = last.text if last else ''
        if last and last.kind in ('image', 'voice', 'sticker', 'file'):
            preview = {'image': '[图片]', 'voice': '[语音]', 'sticker': '[表情]', 'file': '[文件]'}[last.kind]
        return {
            'id': conversation.id,
            'role_id': conversation.role_id,
            'state': state,
            'type': conversation.kind,
            'read_seq': read_seq,
            'unread': unread,
            'last_text': preview,
            'last_sender_id': last.sender_id if last else None,
            'last_sender_name': last.sender_name if last else None,
            'last_seq': last.seq if last else 0,
            'last_at': last.created_at if last else since,
        }

    def emit_conversation(self, *, session: Session, conversation_id: str) -> dict | None:
        conversation = session.get(entity = Conversation, ident = conversation_id)
        if conversation.kind == ConversationKind.SHARED:
            room = session.get(entity = SharedRoom, ident = conversation_id)
            latest, failures = self._shared_details(session = session, group_id = room.id)
            for member, _ in shared_roster(session = session, group_id = conversation_id, with_profiles = False):
                self.shared_summary(
                    session = session, room = room, member = member, details = (latest, failures),
                )
            return
        value = self._summary(session = session, conversation = conversation)
        emit(
            session = session,
            account_id = conversation.account_id,
            kind = 'conversation.upsert',
            entity_id = conversation_id,
            payload = value,
        )
        return value

    def emit_direct(
        self, *, session: Session, contact: DirectContact, members: list[DirectMember],
    ) -> None:
        """同一历史生成各成员自己的入口和未读投影。"""
        conversation = session.get(entity = Conversation, ident = contact.id)
        state = direct_state(contact = contact, members = members)
        for member in members:
            if member.hidden:
                self._emit_hidden(session = session, member = member)
            else:
                self._direct_summary(
                    session = session, contact = contact, member = member,
                    conversation = conversation, state = state, publish = True,
                )

    def _emit_hidden(self, *, session: Session, member: DirectMember) -> None:
        emit(
            session = session, account_id = member.account_id, kind = 'conversation.hidden',
            entity_id = member.contact_id, payload = {},
        )

    def _direct_summary(
        self, *, session: Session, contact: DirectContact, member: DirectMember,
        conversation: Conversation, state: str, publish: bool,
    ) -> dict:
        value = self._summary(
            session = session, conversation = conversation, member = member, state = state, created_at = contact.added_at,
        )
        if publish:
            emit(
                session = session, account_id = member.account_id, kind = 'conversation.upsert',
                entity_id = contact.id, payload = value,
            )
        return value

    def _shared_details(
        self, *, session: Session, group_id: str, cutoff: int | None = None,
    ) -> tuple[Message | None, list]:
        messages = select(Message).where(Message.conversation_id == group_id)
        if cutoff is not None:
            messages = messages.where(Message.seq <= cutoff)
        last = session.scalar(statement = messages.order_by(Message.seq.desc()).limit(1))
        return last, [] if cutoff is not None else self._group_failures(session = session, group_id = group_id)

    def _group_failures(self, *, session: Session, group_id: str) -> list:
        return list(session.execute(statement = select(
            GroupMember.role_id, Role.account_id, Role.config['nickname'].as_string(), ReplyTask.error,
        ).select_from(ReplyTask).join(
            GroupMember, GroupMember.failed_task_id == ReplyTask.id,
        ).join(Role, Role.id == GroupMember.role_id).where(
            GroupMember.group_id == group_id, GroupMember.active.is_(True),
        )).tuples())

    @staticmethod
    def _failure_projection(*, failures: list, account_id: str) -> list[dict]:
        return [
            {'role_id': role_id, 'name': name,
             'error': error if creator == account_id else '角色暂时无法回复', 'retry': creator == account_id}
            for role_id, creator, name, error in failures
        ]

    def shared_summary(
        self, *, session: Session, room: SharedRoom, member: SharedMember, publish: bool = True,
        details: tuple[Message | None, list] | None = None,
    ) -> dict:
        """群会话投影按个人的未读和可读截至位置生成。"""
        last, failures = details if details is not None else self._shared_details(
            session = session, group_id = room.id, cutoff = member.cutoff,
        )
        value = self._summary_value(
            conversation = session.get(entity = Conversation, ident = room.id),
            last = last,
            read_seq = member.read_seq,
            unread = member.unread,
            state = 'active' if member.cutoff is None else 'archived',
            since = room.group.created_at,
        )
        if member.cutoff is None:
            value['reply_failures'] = self._failure_projection(failures = failures, account_id = member.account_id)
        if publish:
            emit(
                session = session, account_id = member.account_id, kind = 'conversation.upsert',
                entity_id = room.id, payload = value,
            )
        return value

    def recipients(self, *, account_id: str, conversation_id: str) -> tuple[str, ...]:
        """提交后唤醒接收端，实际补收仍由账号事件权限决定。"""
        with self.database.session() as session:
            if session.get(entity = SharedRoom, ident = conversation_id) is not None:
                return shared_recipients(session = session, group_id = conversation_id)
            contact = session.get(entity = DirectContact, ident = conversation_id)
            return (account_id, contact.other(account_id = account_id)) if contact else (account_id,)

    def ensure_task(self, *, session: Session, conversation: Conversation) -> None:
        active = session.scalar(
            statement = select(ReplyTask.id).where(
                ReplyTask.conversation_id == conversation.id,
                ReplyTask.status.in_(OPEN_REPLY_STATES),
            )
        )
        pending = session.scalar(
            statement = pending_messages(conversation_id = conversation.id).limit(1)
        )
        role = session.get(entity = Role, ident = conversation.role_id)
        if active is None and pending is not None and role.state == 'active':
            session.add(
                instance = ReplyTask(
                    id = str(uuid4()),
                    account_id = conversation.account_id,
                    role_id = role.id,
                    conversation_id = conversation.id,
                    status = 'queued',
                    created_at = time.time(),
                )
            )

    def relationship_changed(self, *, session: Session, role: Role) -> None:
        """停用在事务内撤销发布资格，恢复只重新判断用户待处理输入。"""
        if role.state == 'active':
            self.ensure_task(
                session = session,
                conversation = session.get(entity = Conversation, ident = role.conversation_id),
            )
        else:
            session.execute(
                statement = update(ReplyTask)
                .where(
                    ReplyTask.conversation_id == role.conversation_id,
                    ReplyTask.status.in_(OPEN_REPLY_STATES),
                )
                .values(status = 'paused')
            )
            cancel_wakes(session = session, conversation_id = role.conversation_id)
        self.emit_conversation(session = session, conversation_id = role.conversation_id)

    def interaction_state(self, *, session: Session, access: ChatAccess) -> str:
        if access.shared is not None:
            return 'active' if access.shared.cutoff is None else 'archived'
        if access.contact is not None:
            return direct_state(
                contact = access.contact, members = direct_members(session = session, contact_id = access.contact.id),
            )
        conversation = access.conversation
        if conversation.kind == ConversationKind.GROUP:
            return session.get(entity = GroupRoom, ident = conversation.id).state
        return session.get(entity = Role, ident = conversation.role_id).state

    def send(
        self,
        *,
        account_id: str,
        conversation_id: str,
        message_id: str,
        text: str,
        mentioned_ids: frozenset[str] = frozenset(),
        reference_id: str | None = None,
        nudge_target_id: str | None = None,
        asset_id: str | None = None,
        membership_id: str | None = None,
    ) -> dict:
        """同一消息 ID 重试返回同一条正式记录。"""
        links = Links(mentioned = mentioned_ids, reference = reference_id, nudge = nudge_target_id)
        with self.database.session(write = True) as session:
            access = require_chat(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            conversation = access.conversation
            state = self.interaction_state(session = session, access = access)
            if state in ('revoked', 'dissolved'):
                raise AccountError(message = '会话已关闭', status = 410)
            existing = session.scalar(statement = select(Message).where(Message.id == message_id))
            if existing is not None:
                attachment = session.get(entity = MessageAsset, ident = existing.id)
                if (
                    existing.account_id != account_id
                    or existing.conversation_id != conversation_id
                    or existing.sender_kind != 'user'
                    or (access.shared is not None and access.shared.cutoff is not None
                        and existing.seq > access.shared.cutoff)
                    or (existing.kind != 'nudge' and existing.text != text)
                    or (existing.kind == 'nudge') != bool(nudge_target_id)
                    or (attachment.asset_id if attachment else None) != asset_id
                ):
                    raise AccountError(message = '消息重试内容不一致', status = 409)
                recorded = read_links(session = session, rows = [existing])[existing.id]
                if recorded != links:
                    raise AccountError(message = '消息重试关联不一致', status = 409)
                return message_payloads(
                    session = session, rows = [existing], include_notes = access.exposes_media_notes,
                )[0]
            if state == 'archived':
                raise AccountError(message = '当前群聊为只读历史', status = 409)
            if access.shared is not None and access.shared.membership_id != membership_id:
                raise AccountError(message = '群成员关系已更新，请检查待发送的消息', status = 409)
            if state != 'active':
                detail = '请重新添加好友后发送消息' if state == 'removed' else '当前会话已停用'
                raise AccountError(message = detail, status = 409)

            if access.shared is not None:
                group = session.get(entity = GroupRoom, ident = conversation_id)
                names = {person['id']: person['name'] for person in model_roster(
                    session = session, room = group, account_id = account_id,
                )}
            elif access.contact is not None:
                user = session.get(entity = Account, ident = account_id)
                peer = session.get(entity = Account, ident = access.contact.other(account_id = account_id))
                names = {account_id: user.nickname, peer.id: peer.nickname}
            elif conversation.kind == ConversationKind.GROUP:
                room = session.get(entity = GroupRoom, ident = conversation_id)
                roster = model_roster(session = session, room = room, account_id = account_id)
                names = {person['id']: person['name'] for person in roster}
            else:
                user = session.get(entity = Account, ident = account_id)
                role = session.get(entity = Role, ident = conversation.role_id)
                names = {account_id: user.nickname, role.id: role.config['nickname']}
            if mentioned_ids - names.keys() or (nudge_target_id and nudge_target_id not in names):
                raise AccountError(message = '目标身份不在此会话')
            if (
                reference_id
                and session.scalar(statement = access.records().with_only_columns(Message.id)
                    .where(Message.id == reference_id))
                is None
            ):
                raise AccountError(message = '引用的消息不在此会话')
            asset = resolve_asset(session = session, asset_id = asset_id, account_id = account_id) if asset_id else None
            message = Message(
                id = message_id,
                account_id = account_id,
                conversation_id = conversation_id,
                sender_id = account_id,
                sender_kind = 'user',
                sender_name = names[account_id],
                kind = 'nudge' if nudge_target_id else asset.kind if asset else 'text',
                nudge_target_id = nudge_target_id,
                text = f'拍了拍{names[nudge_target_id]}' if nudge_target_id else text,
                created_at = now_text(),
                received_at = time.time(),
            )
            value = self.publish_message(
                session = session, message = message, links = links, asset = asset,
                include_notes = access.exposes_media_notes,
            )
            if access.shared is not None:
                cancel_wakes(session = session, conversation_id = conversation_id, group_default = True)
                self.emit_conversation(session = session, conversation_id = conversation_id)
                return value
            if access.contact is not None:
                self.emit_direct(
                    session = session, contact = access.contact,
                    members = direct_members(session = session, contact_id = conversation_id),
                )
                return value
            cancel_wakes(
                session = session, conversation_id = conversation_id,
                group_default = conversation.kind == ConversationKind.GROUP,
            )
            if conversation.kind == ConversationKind.PRIVATE:
                conversation.failed_task_id = None
                self.ensure_task(session = session, conversation = conversation)
            self.emit_conversation(session = session, conversation_id = conversation_id)
            return value

    def publish_message(
        self, *, session: Session, message: Message, links: Links = Links(),
        asset: Asset | None = None, include_notes: bool = True,
    ) -> dict:
        session.add(instance = message)
        session.flush()
        if session.get(entity = Conversation, ident = message.conversation_id).kind == ConversationKind.SHARED:
            session.execute(statement = update(SharedMember).where(
                SharedMember.group_id == message.conversation_id,
                SharedMember.cutoff.is_(None),
                SharedMember.account_id != message.sender_id,
            ).values(unread = SharedMember.unread + 1))
        save_links(session = session, message_id = message.id, links = links)
        media = None
        if asset is not None:
            session.add(instance = MessageAsset(message_id = message.id, asset_id = asset.id))
            session.flush()
            media = attached(
                session = session, message_ids = [message.id], include_notes = include_notes,
            )[message.id]
        value = message_payload(
            message, links = links, asset = media,
            references = reference_previews(session = session, links = {message.id: links}),
        )
        for account_id in message_audience(session = session, message = message):
            emit(
                session = session,
                account_id = account_id,
                kind = 'message.upsert',
                entity_id = message.id,
                payload = value,
            )
        return value

    def _readable(self, *, session: Session, account_id: str, conversation_id: str) -> ChatAccess:
        access = require_chat(session = session, conversation_id = conversation_id, account_id = account_id)
        if self.interaction_state(session = session, access = access) in ('revoked', 'dissolved'):
            raise AccountError(message = '会话已关闭', status = 410)
        return access

    def history(
        self, *, account_id: str, conversation_id: str, before: int | None = None,
        after: int | None = None, anchor_id: str | None = None, limit: int = 100,
    ) -> dict:
        if sum(value is not None for value in (before, after, anchor_id)) > 1:
            raise AccountError(message = '请选择一个历史定位方式', status = 422)
        with self.database.session() as session:
            access = self._readable(session = session, account_id = account_id, conversation_id = conversation_id)
            return chat_history.page(
                session = session, access = access, limit = limit,
                before = before, after = after, anchor_id = anchor_id,
            )

    def search(self, *, account_id: str, conversation_id: str, query: str, before: int | None, limit: int) -> dict:
        with self.database.session() as session:
            access = self._readable(session = session, account_id = account_id, conversation_id = conversation_id)
            return chat_history.search(
                session = session, access = access, query = query, before = before, limit = limit,
            )

    def search_visible(self, *, account_id: str, query: str, before: int | None, limit: int) -> dict:
        with self.database.session() as session:
            return chat_history.search_visible(
                session = session, account_id = account_id, query = query, before = before, limit = limit,
            )

    def mark_read(self, *, account_id: str, conversation_id: str, seq: int) -> dict:
        with self.database.session(write = True) as session:
            access = require_chat(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            conversation = access.conversation
            latest = session.scalar(statement = access.records().with_only_columns(func.max(Message.seq))) or 0
            target = min(seq, latest)
            if access.shared is not None:
                publish = target > access.shared.read_seq
                if publish:
                    count = session.scalar(statement = access.records().with_only_columns(func.count()).where(
                        Message.seq > access.shared.read_seq, Message.seq <= target,
                        Message.sender_id != account_id,
                    ))
                    access.shared.unread = max(0, access.shared.unread - count)
                    access.shared.read_seq = target
                return self.shared_summary(
                    session = session, member = access.shared, publish = publish,
                    room = session.get(entity = SharedRoom, ident = conversation_id),
                )
            if access.member is not None:
                publish = target > access.member.read_seq
                if publish:
                    access.member.read_seq = target
                return self._direct_summary(
                    session = session, conversation = conversation, contact = access.contact,
                    member = access.member, state = self.interaction_state(session = session, access = access),
                    publish = publish,
                )
            if target <= conversation.read_seq:
                return self._summary(session = session, conversation = conversation)
            conversation.read_seq = target
            return self.emit_conversation(session = session, conversation_id = conversation_id)

    def retry(self, *, account_id: str, conversation_id: str, role_id: str | None = None) -> None:
        with self.database.session(write = True) as session:
            access = require_chat(
                session = session, conversation_id = conversation_id, account_id = account_id
            )
            conversation = access.conversation
            if conversation.kind == ConversationKind.HUMAN:
                raise AccountError(message = '真人会话没有角色回复任务', status = 404)
            if access.shared is not None and access.shared.cutoff is not None:
                raise AccountError(message = '当前群聊为只读历史', status = 409)
            if self.interaction_state(session = session, access = access) != 'active':
                raise AccountError(message = '当前会话已停用', status = 409)
            identity = role_id or conversation.role_id
            role = session.get(entity = Role, ident = identity) if identity else None
            if role is None or role.account_id != account_id:
                raise AccountError(message = '只有角色创建者可以重试', status = 403)
            if conversation.kind == ConversationKind.PRIVATE:
                if identity != conversation.role_id:
                    raise AccountError(message = '当前会话没有该角色', status = 404)
                source = conversation
            else:
                source = session.get(entity = GroupMember, ident = (conversation_id, identity))
                if source is None or not source.active:
                    raise AccountError(message = '当前会话没有该角色', status = 404)
            if source.failed_task_id is None:
                return
            opened = session.scalar(statement = select(ReplyTask.id).where(
                ReplyTask.conversation_id == conversation_id, ReplyTask.role_id == identity,
                ReplyTask.status.in_(OPEN_REPLY_STATES),
            ))
            if opened is not None:
                raise AccountError(message = '该角色正在处理新消息', status = 409)
            failed = session.get(entity = ReplyTask, ident = source.failed_task_id)
            failed.status = 'queued'
            failed.error = None
            failed.config_snapshot = None
            failed.wake_id = None
            failed.claim_after = 0
            failed.protect_first = True
            failed.manual_retry = True
            source.failed_task_id = None
            self.emit_conversation(session = session, conversation_id = conversation_id)
