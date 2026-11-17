"""账号认证、资料修改及其原子同步事件。"""

import hashlib
import hmac
import json
import secrets
import sqlite3
import time
from datetime import datetime, timezone
from uuid import uuid4

from aichat.config import ServerOptions
from aichat.storage import Database


class AccountError(Exception):
    """对外可表达的账号操作失败。"""

    def __init__(self, *, message: str, status: int = 400) -> None:
        self.message = message
        self.status = status


def password_hash(*, password: str, salt: bytes | None = None) -> str:
    """每个口令使用独立盐，服务器仅保存 scrypt 结果。"""
    actual_salt = salt or secrets.token_bytes(nbytes = 16)
    digest = hashlib.scrypt(
        password = password.encode(),
        salt = actual_salt,
        n = 16384,
        r = 8,
        p = 1,
    )
    return actual_salt.hex() + ':' + digest.hex()


def profile(row: sqlite3.Row) -> dict:
    """从账号记录生成可同步的公开资料。"""
    return {
        key: row[key] for key in ('id', 'username', 'nickname', 'avatar', 'timezone', 'created_at')
    }


def publish_profile(*, connection: sqlite3.Connection, account_id: str) -> dict:
    """在资料事务内写入完整投影，客户端可幂等覆盖。"""
    value = profile(
        connection.execute('SELECT * FROM accounts WHERE id = ?', (account_id,)).fetchone()
    )
    connection.execute(
        'INSERT INTO events(id, account_id, kind, entity_id, payload, created_at) VALUES (?, ?, ?, ?, ?, ?)',
        (
            str(uuid4()),
            account_id,
            'profile.upsert',
            account_id,
            json.dumps(obj = value),
            datetime.now(tz = timezone.utc).isoformat(),
        ),
    )
    return value


class Accounts:
    """统一处理管理员创建、设备会话与个人资料。"""

    def __init__(self, *, database: Database, options: ServerOptions) -> None:
        self.database = database
        self.options = options

    def create(self, *, username: str, password: str, nickname: str) -> str:
        """创建独立账号并发布首个资料事件。"""
        account_id = str(uuid4())
        try:
            with self.database.connect() as connection:
                connection.execute(
                    'INSERT INTO accounts(id, username, password_hash, nickname, timezone, created_at) VALUES (?, ?, ?, ?, ?, ?)',
                    (
                        account_id,
                        username,
                        password_hash(password = password),
                        nickname,
                        'Asia/Shanghai',
                        datetime.now(tz = timezone.utc).isoformat(),
                    ),
                )
                publish_profile(connection = connection, account_id = account_id)
        except sqlite3.IntegrityError as error:
            raise AccountError(message = '账号已存在') from error
        return account_id

    def login(self, *, username: str, password: str, device_id: str) -> dict:
        """每台设备持有独立会话，同设备重新登录替换旧会话。"""
        failure = None
        with self.database.connect() as connection:
            connection.execute('BEGIN IMMEDIATE')
            row = connection.execute(
                'SELECT * FROM accounts WHERE username = ?', (username,)
            ).fetchone()
            if row is None:
                password_hash(password = password)
                failure = AccountError(message = '账号或密码错误', status = 401)
            elif row['locked_until'] > time.time():
                failure = AccountError(message = '请稍后再试', status = 429)
            elif not hmac.compare_digest(
                password_hash(
                    password = password, salt = bytes.fromhex(row['password_hash'].split(':')[0])
                ),
                row['password_hash'],
            ):
                failures = row['login_failures'] + 1
                locked_until = (
                    time.time() + self.options.login_cooldown_seconds
                    if failures >= self.options.login_attempts
                    else 0
                )
                connection.execute(
                    'UPDATE accounts SET login_failures = ?, locked_until = ? WHERE id = ?',
                    (0 if locked_until else failures, locked_until, row['id']),
                )
                failure = AccountError(message = '账号或密码错误', status = 401)
            else:
                token = secrets.token_urlsafe(nbytes = 32)
                connection.execute(
                    'UPDATE accounts SET login_failures = 0, locked_until = 0 WHERE id = ?',
                    (row['id'],),
                )
                connection.execute(
                    'DELETE FROM sessions WHERE account_id = ? AND device_id = ?',
                    (row['id'], device_id),
                )
                connection.execute(
                    'INSERT INTO sessions VALUES (?, ?, ?, ?)',
                    (
                        hashlib.sha256(token.encode()).hexdigest(),
                        row['id'],
                        device_id,
                        time.time() + self.options.session_days * 86400,
                    ),
                )
                result = {'token': token, 'account': profile(row)}
        if failure:
            raise failure
        return result

    def authenticate(self, *, token: str) -> str:
        """只按服务端会话归属确定当前账号。"""
        with self.database.connect() as connection:
            row = connection.execute(
                'SELECT account_id FROM sessions WHERE token_hash = ? AND expires_at > ?',
                (hashlib.sha256(token.encode()).hexdigest(), time.time()),
            ).fetchone()
        if row is None:
            raise AccountError(message = '请重新登录', status = 401)
        return row['account_id']

    def logout(self, *, token: str) -> None:
        with self.database.connect() as connection:
            connection.execute(
                'DELETE FROM sessions WHERE token_hash = ?',
                (hashlib.sha256(token.encode()).hexdigest(),),
            )

    def update(self, *, account_id: str, changes: dict) -> dict:
        """仅写入此次提交的字段，保留其他设备修改的字段。"""
        with self.database.connect() as connection:
            connection.execute('BEGIN IMMEDIATE')
            for field, value in changes.items():
                connection.execute(
                    f'UPDATE accounts SET {field} = ? WHERE id = ?', (value, account_id)
                )
            return publish_profile(connection = connection, account_id = account_id)

    def get(self, *, account_id: str) -> dict:
        """读取当前登录账号的公开资料。"""
        with self.database.connect() as connection:
            return profile(
                connection.execute('SELECT * FROM accounts WHERE id = ?', (account_id,)).fetchone()
            )
