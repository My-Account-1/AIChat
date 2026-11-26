"""账号认证、资料修改及其原子同步事件。"""

import hashlib
import hmac
import secrets
import time
from collections.abc import Callable
from datetime import datetime, timezone
from threading import BoundedSemaphore
from uuid import uuid4

from pydantic import BaseModel, Field
from sqlalchemy import delete, select, update
from sqlalchemy.exc import IntegrityError

from aichat.storage.shared_groups import SharedAvatar
from aichat.config import ServerOptions
from aichat.contract import SyncKind
from aichat.storage.database import Database
from aichat.modules.sync import current_projection, emit
from aichat.storage.tables import Account, DeviceSession, ReplyTask


class AccountCredentials(BaseModel):
    """管理员建号与设备登录共用的凭据输入。"""

    username: str = Field(min_length = 1, max_length = 64)
    password: str = Field(min_length = 1, max_length = 256)


class AccountError(Exception):
    """对外可表达的业务操作失败。"""

    def __init__(self, *, message: str, status: int = 400, code: str | None = None) -> None:
        self.message = message
        self.status = status
        self.code = code


def store_avatar(*, session, avatar: str | None) -> str | None:
    """多个身份使用同一张头像时复用头像正文。"""
    if not avatar:
        return None
    avatar_id = hashlib.sha256(avatar.encode('ascii')).hexdigest()
    if session.get(entity = SharedAvatar, ident = avatar_id) is None:
        session.add(instance = SharedAvatar(id = avatar_id, data = avatar))
        session.flush()
    return avatar_id


def password_hash(*, password: str, salt: bytes | None = None) -> str:
    """每个口令使用独立盐，服务器仅保存 scrypt 结果。"""
    actual_salt = salt or secrets.token_bytes(nbytes = 16)
    digest = hashlib.scrypt(password = password.encode(), salt = actual_salt, n = 16384, r = 8, p = 1)
    return actual_salt.hex() + ':' + digest.hex()


def profile(account: Account) -> dict:
    """生成可同步的公开资料。"""
    return {
        key: getattr(account, key)
        for key in ('id', 'username', 'nickname', 'avatar', 'timezone', 'created_at')
    }


class Accounts:
    """统一处理管理员创建、设备会话与个人资料。"""

    def __init__(self, *, database: Database, options: ServerOptions) -> None:
        self.database = database
        self.options = options
        self.password_workers = BoundedSemaphore(value = 2)

    def create(self, *, username: str, password: str, nickname: str) -> str:
        """创建独立账号并发布首个资料事件。"""
        account = Account(
            id = str(uuid4()),
            username = username,
            password_hash = password_hash(password = password),
            nickname = nickname,
            timezone = 'Asia/Shanghai',
            created_at = datetime.now(tz = timezone.utc).isoformat(),
        )
        try:
            with self.database.session(write = True) as session:
                session.add(instance = account)
                emit(
                    session = session,
                    account_id = account.id,
                    kind = 'profile.upsert',
                    entity_id = account.id,
                    payload = profile(account),
                )
        except IntegrityError as error:
            raise AccountError(message = '账号已存在') from error
        return account.id

    def login(self, *, username: str, password: str, device_id: str, public_key: str) -> dict:
        """每台设备持有独立会话，同设备重新登录替换旧会话。"""
        with self.database.session() as session:
            candidate = session.scalar(statement = select(Account).where(Account.username == username))
        if candidate is not None and candidate.locked_until > time.time():
            raise AccountError(message = '请稍后再试', status = 429)
        if not self.password_workers.acquire(blocking = False):
            raise AccountError(message = '登录服务繁忙，请稍后再试', status = 429)
        try:
            stored = candidate.password_hash if candidate else None
            calculated = password_hash(
                password = password, salt = bytes.fromhex(stored.split(':')[0]) if stored else None,
            )
        finally:
            self.password_workers.release()
        if candidate is None:
            raise AccountError(message = '账号或密码错误', status = 401)
        failure = None
        with self.database.session(write = True) as session:
            account = session.get(entity = Account, ident = candidate.id)
            if account.locked_until > time.time():
                failure = AccountError(message = '请稍后再试', status = 429)
            elif not hmac.compare_digest(calculated, account.password_hash):
                account.login_failures += 1
                if account.login_failures >= self.options.login_attempts:
                    account.locked_until = time.time() + self.options.login_cooldown_seconds
                    account.login_failures = 0
                failure = AccountError(message = '账号或密码错误', status = 401)
            else:
                session_id = str(uuid4())
                account.login_failures = 0
                account.locked_until = 0
                session.execute(
                    statement = delete(DeviceSession).where(
                        DeviceSession.account_id == account.id, DeviceSession.device_id == device_id
                    )
                )
                session.add(
                    instance = DeviceSession(
                        id = session_id,
                        public_key = public_key,
                        account_id = account.id,
                        device_id = device_id,
                        expires_at = time.time() + self.options.session_days * 86400,
                    )
                )
                result = {
                    'session_id': session_id,
                    'account': current_projection(
                        session = session, account_id = account.id, kind = SyncKind.PROFILE, entity_id = account.id,
                    ),
                }
        if failure:
            raise failure
        return result

    def device_session(self, *, session_id: str) -> DeviceSession:
        """只按服务端会话归属确定当前账号。"""
        with self.database.session() as session:
            value = session.get(entity = DeviceSession, ident = session_id)
            if value is None or value.expires_at <= time.time():
                raise AccountError(message = '请重新登录', status = 401)
            return value

    def logout(self, *, session_id: str) -> None:
        with self.database.session(write = True) as session:
            session.execute(
                statement = delete(DeviceSession).where(DeviceSession.id == session_id)
            )

    def update(
        self, *, account_id: str, changes: dict, project_contacts: Callable[..., None],
    ) -> dict:
        """只写入此次提交字段，保留其他设备修改的字段。"""
        with self.database.session(write = True) as session:
            account = session.get(entity = Account, ident = account_id)
            if changes.get('timezone', account.timezone) != account.timezone:
                session.execute(statement = update(ReplyTask).where(
                    ReplyTask.account_id == account_id,
                    ReplyTask.status == 'queued',
                    ReplyTask.quiet_gate.is_not(None),
                ).values(claim_after = 0))
            for name, value in changes.items():
                setattr(account, name, value)
            if 'avatar' in changes:
                account.avatar_id = store_avatar(session = session, avatar = account.avatar)
            result = emit(
                session = session,
                account_id = account_id,
                kind = 'profile.upsert',
                entity_id = account_id,
                payload = profile(account),
            )
            if changes.keys() & {'nickname', 'avatar'}:
                project_contacts(session = session, account_id = account_id)
            return result

    def get(self, *, account_id: str) -> dict:
        with self.database.session() as session:
            return current_projection(
                session = session, account_id = account_id, kind = SyncKind.PROFILE, entity_id = account_id,
            )
