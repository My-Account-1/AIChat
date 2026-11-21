"""真人好友申请和双边关系。"""

from typing import Literal
from uuid import uuid4

from sqlalchemy import select
from sqlalchemy.orm import Session

from aichat.modules.accounts import AccountError
from aichat.modules.chat.access import direct_members
from aichat.modules.chat.conversations import ChatStore, now_text
from aichat.modules.sync import emit
from aichat.storage.contacts import ContactRequest, DirectContact, DirectMember
from aichat.storage.tables import Account, Conversation, ConversationKind


ContactAction = Literal['stop', 'resume', 'delete', 'remark']


def public_account(account: Account) -> dict:
    return {key: getattr(account, key) for key in ('id', 'username', 'nickname', 'avatar')}


class HumanContacts:
    """关系变更、会话投影和通知收件人共享一次写事务。"""

    def __init__(self, *, chat: ChatStore) -> None:
        self.chat = chat
        self.database = chat.database

    def _pair(self, *, session: Session, account_id: str, peer_id: str) -> DirectContact | None:
        first, second = sorted((account_id, peer_id))
        return session.scalar(statement = select(DirectContact).where(
            DirectContact.first_id == first, DirectContact.second_id == second,
        ))

    def _project(
        self, *, session: Session, contact: DirectContact, member: DirectMember,
        members: list[DirectMember],
    ) -> dict:
        peer_id = contact.other(account_id = member.account_id)
        peer = session.get(entity = Account, ident = peer_id)
        stopped = any(item.stopped for item in members)
        request = session.get(entity = ContactRequest, ident = contact.pending_id) if contact.pending_id else None
        return {
            'id': peer_id,
            'peer': public_account(peer),
            'conversation_id': contact.id if contact.added_at else None,
            'added_at': contact.added_at,
            'active': contact.active,
            'visible': not member.hidden,
            'stopped': stopped,
            'stopped_by_me': member.stopped,
            'remark': member.remark,
            'request_id': contact.pending_id,
            'incoming': request is not None and request.account_id != member.account_id,
            'friendship_id': contact.accepted_id,
            'revision': contact.revision,
        }

    def _view(self, *, session: Session, contact: DirectContact, account_id: str) -> dict:
        members = direct_members(session = session, contact_id = contact.id)
        member = next(item for item in members if item.account_id == account_id)
        return self._project(session = session, contact = contact, member = member, members = members)

    def _emit(
        self, *, session: Session, contact: DirectContact, members: list[DirectMember],
        account_id: str | None = None,
    ) -> None:
        contact.revision += 1
        for member in members:
            if account_id is not None and member.account_id != account_id:
                continue
            value = self._project(session = session, contact = contact, member = member, members = members)
            emit(
                session = session, account_id = member.account_id, kind = 'contact.upsert',
                entity_id = value['id'], payload = value,
            )

    def lookup(self, *, account_id: str, username: str) -> dict:
        """只按同服务器的完整账号名查找。"""
        with self.database.session() as session:
            peer = session.scalar(statement = select(Account).where(
                Account.username == username.strip(), Account.id != account_id,
            ))
            if peer is None:
                raise AccountError(message = '未找到该账号', status = 404)
            contact = self._pair(session = session, account_id = account_id, peer_id = peer.id)
            return {
                'peer': public_account(peer),
                'contact': self._view(session = session, contact = contact, account_id = account_id) if contact else None,
            }

    def request(self, *, account_id: str, peer_id: str, request_id: str) -> dict:
        """交叉申请共用待处理记录，收件人明确同意后建立关系。"""
        with self.database.session(write = True) as session:
            contact = self._pair(session = session, account_id = account_id, peer_id = peer_id)
            receipt = session.get(entity = ContactRequest, ident = request_id)
            if receipt is not None:
                if contact is None or receipt.contact_id != contact.id or receipt.account_id != account_id:
                    raise AccountError(message = '申请标识已使用', status = 409)
                return self._view(session = session, contact = contact, account_id = account_id)

            if contact is None:
                if peer_id == account_id or session.get(entity = Account, ident = peer_id) is None:
                    raise AccountError(message = '未找到该账号', status = 404)
                first, second = sorted((account_id, peer_id))
                contact = DirectContact(id = str(uuid4()), first_id = first, second_id = second)
                session.add(instance = contact)
                session.flush()
                session.add_all(instances = [
                    DirectMember(contact_id = contact.id, account_id = person) for person in (first, second)
                ])
            members = direct_members(session = session, contact_id = contact.id)
            if any(item.stopped for item in members):
                raise AccountError(message = '联系已停用', status = 409)

            session.add(instance = ContactRequest(id = request_id, contact_id = contact.id, account_id = account_id))
            if not contact.active and contact.pending_id is None:
                contact.pending_id = request_id
                self._emit(session = session, contact = contact, members = members)
            return self._view(session = session, contact = contact, account_id = account_id)

    def accept(self, *, account_id: str, request_id: str) -> dict:
        """收件人同意当前申请，首次建立或恢复原有私聊。"""
        with self.database.session(write = True) as session:
            request = session.get(entity = ContactRequest, ident = request_id)
            member = session.get(entity = DirectMember, ident = (request.contact_id, account_id)) if request else None
            if member is None or request.account_id == account_id:
                raise AccountError(message = '申请不存在', status = 404)
            contact = session.get(entity = DirectContact, ident = member.contact_id)
            members = direct_members(session = session, contact_id = contact.id)
            if contact.active and contact.accepted_id == request_id:
                return self._project(session = session, contact = contact, member = member, members = members)
            if contact.pending_id != request_id or any(item.stopped for item in members):
                raise AccountError(message = '申请已失效', status = 409)

            if contact.added_at is None:
                contact.added_at = now_text()
                session.add(instance = Conversation(
                    id = contact.id, account_id = contact.first_id, kind = ConversationKind.HUMAN,
                ))
            contact.pending_id = None
            contact.accepted_id = request_id
            contact.active = True
            for item in members:
                item.hidden = False
            self._emit(session = session, contact = contact, members = members)
            self.chat.emit_direct(session = session, contact = contact, members = members)
            return self._project(session = session, contact = contact, member = member, members = members)

    def change(
        self, *, account_id: str, peer_id: str, action: ContactAction, friendship_id: str,
        remark: str = '',
    ) -> dict:
        """变更本方设置。删除只隐藏当前账号，重新同意后恢复入口。"""
        with self.database.session(write = True) as session:
            contact = self._pair(session = session, account_id = account_id, peer_id = peer_id)
            if contact is None or contact.accepted_id is None:
                raise AccountError(message = '联系人不存在', status = 404)
            if contact.accepted_id != friendship_id:
                raise AccountError(message = '好友关系已更新', status = 409)
            members = direct_members(session = session, contact_id = contact.id)
            member = next(item for item in members if item.account_id == account_id)
            changed = True
            if action == 'delete' and not member.hidden:
                member.hidden = True
                contact.active = False
                contact.pending_id = None
            elif action == 'stop' and contact.active and not member.stopped:
                member.stopped = True
            elif action == 'resume' and member.stopped:
                member.stopped = False
            elif action == 'remark' and not member.hidden and member.remark != remark:
                member.remark = remark
            else:
                changed = False

            if changed:
                self._emit(
                    session = session, contact = contact, members = members,
                    account_id = account_id if action == 'remark' else None,
                )
                if action != 'remark':
                    self.chat.emit_direct(session = session, contact = contact, members = members)
            return self._project(session = session, contact = contact, member = member, members = members)

    def profile_changed(self, *, session: Session, account_id: str) -> list[str]:
        """资料变更随原资料写入同步至有联系人投影的账号。"""
        contacts = session.scalars(statement = select(DirectContact).join(
            DirectMember, DirectMember.contact_id == DirectContact.id,
        ).where(DirectMember.account_id == account_id))
        peers = []
        for contact in contacts:
            peer = contact.other(account_id = account_id)
            self._emit(
                session = session, contact = contact,
                members = direct_members(session = session, contact_id = contact.id),
                account_id = peer,
            )
            peers.append(peer)
        return peers
