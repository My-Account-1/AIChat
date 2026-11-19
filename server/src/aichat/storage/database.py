"""SQLAlchemy 会话、SQLite 事务及服务器身份。"""

from contextlib import contextmanager
from pathlib import Path
from uuid import uuid4

import sqlite_vec
from sqlalchemy import create_engine, event, inspect
from sqlalchemy.orm import Session

from aichat.storage.tables import Base, ServerIdentity
# 注册各 Module 的 ORM 实体，供统一创建表结构。
from aichat.storage import activity, groups, media, memory, moments  # noqa: F401


class Database:
    """每个业务操作独立 Session，写事务先取得 SQLite 写入资格。"""

    def __init__(self, *, directory: Path) -> None:
        directory.mkdir(parents = True, exist_ok = True)
        self.path = directory / 'aichat.db'
        self.engine = create_engine(
            url = 'sqlite:///' + self.path.as_posix(),
            connect_args = {'check_same_thread': False, 'timeout': 10},
        )

        @event.listens_for(target = self.engine, identifier = 'connect')
        def configure_connection(connection, record):
            connection.isolation_level = None
            connection.enable_load_extension(True)
            try:
                sqlite_vec.load(conn = connection)
            finally:
                connection.enable_load_extension(False)
            cursor = connection.cursor()
            cursor.execute('PRAGMA foreign_keys = ON')
            cursor.execute('PRAGMA journal_mode = WAL')
            cursor.close()

        @event.listens_for(target = self.engine, identifier = 'begin')
        def begin_transaction(connection):
            connection.exec_driver_sql(
                'BEGIN IMMEDIATE'
                if connection.get_execution_options().get('sqlite_write')
                else 'BEGIN'
            )

        schema = inspect(self.engine)
        required_columns = {'reply_tasks': 'activity_kind', 'moment_clocks': 'focus_ids'}
        for table, required in required_columns.items():
            if not schema.has_table(table):
                continue
            fields = {column['name'] for column in schema.get_columns(table)}
            if required not in fields:
                self.engine.dispose()
                raise RuntimeError('数据库结构与运行版本不一致，请使用同版本数据目录或新的 data_dir。')
        Base.metadata.create_all(bind = self.engine)
        with self.engine.begin() as connection:
            connection.exec_driver_sql(
                'CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5(tokens, tokenize = "unicode61")'
            )
            connection.exec_driver_sql(
                'CREATE VIRTUAL TABLE IF NOT EXISTS moment_fts USING fts5(tokens, tokenize = "unicode61")'
            )
        with self.session(write = True) as session:
            identity = session.get(entity = ServerIdentity, ident = 'server_id')
            if identity is None:
                identity = ServerIdentity(key = 'server_id', value = str(uuid4()))
                session.add(instance = identity)
            self.server_id = identity.value

    @contextmanager
    def session(self, *, write: bool = False):
        """提交完整业务事务后释放会话，网络调用在事务外执行。"""
        with Session(bind = self.engine, expire_on_commit = False) as session:
            with session.begin():
                session.connection(execution_options = {'sqlite_write': write})
                yield session
