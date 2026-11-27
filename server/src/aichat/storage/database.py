"""SQLAlchemy 会话、SQLite 事务及服务器身份。"""

from collections.abc import Callable
from contextlib import contextmanager
from pathlib import Path
from unicodedata import normalize
from uuid import uuid4

import sqlite_vec
from sqlalchemy import create_engine, event, inspect
from sqlalchemy.engine import URL
from sqlalchemy.orm import Session

from aichat.storage.tables import Base, ServerIdentity
# 注册各 Module 的 ORM 实体，供统一创建表结构。
from aichat.storage import activity, contacts, groups, media, memory, moments  # noqa: F401
from aichat.storage import shared_groups  # noqa: F401


SCHEMA_VERSION = 1
DATABASE_FILENAME = 'aichat.db'
KEYWORD_INDEX_TABLES = ('memory_fts', 'moment_fts')


class Database:
    """每个业务操作独立 Session，写事务先取得 SQLite 写入资格。"""

    def __init__(self, *, directory: Path) -> None:
        directory.mkdir(parents = True, exist_ok = True)
        self.path = directory / DATABASE_FILENAME
        self.on_sync_commit: Callable[[set[str]], None] | None = None
        self.engine = create_engine(
            url = URL.create(drivername = 'sqlite', database = self.path.as_posix()),
            connect_args = {'check_same_thread': False, 'timeout': 10},
        )

        @event.listens_for(target = self.engine, identifier = 'connect')
        def configure_connection(connection, record):
            connection.isolation_level = None
            connection.create_function(
                'search_fold', 1, lambda value: normalize('NFKC', value).casefold() if value else '',
                deterministic = True,
            )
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

        try:
            self._initialize_schema()
        except Exception:
            self.engine.dispose()
            raise
        with self.session(write = True) as session:
            identity = session.get(entity = ServerIdentity, ident = 'server_id')
            if identity is None:
                identity = ServerIdentity(key = 'server_id', value = str(uuid4()))
                session.add(instance = identity)
            self.server_id = identity.value

    def _initialize_schema(self) -> None:
        """检查已有数据库的完整结构，或在同一写事务中建立新库。"""
        with self.engine.connect().execution_options(sqlite_write = True) as connection, connection.begin():
            stored_version = connection.exec_driver_sql('PRAGMA user_version').scalar_one()
            if stored_version == SCHEMA_VERSION:
                schema = inspect(connection)
                table_names = set(schema.get_table_names())
                missing_indexes = [name for name in KEYWORD_INDEX_TABLES if name not in table_names]
                if missing_indexes:
                    raise RuntimeError(
                        f'数据库缺少关键词索引表 {"、".join(missing_indexes)}。'
                        '请恢复完整备份，或明确设置新的 data_dir。'
                    )
                if any(
                    not schema.has_table(table.name)
                    or set(table.columns.keys()) != {column['name'] for column in schema.get_columns(table.name)}
                    for table in Base.metadata.sorted_tables
                ):
                    raise RuntimeError('当前候选需要完整的数据结构，请设置新的 data_dir。')
                old_moment_projection = connection.exec_driver_sql(
                    "SELECT 1 FROM sync_projections WHERE family = 'moment' LIMIT 1"
                ).first()
                if old_moment_projection is not None:
                    raise RuntimeError('当前候选需要分页与增量朋友圈数据，请设置新的 data_dir。')
                return
            has_tables = connection.exec_driver_sql(
                "SELECT 1 FROM sqlite_schema WHERE type = 'table' LIMIT 1"
            ).first() is not None
            if stored_version != 0 or has_tables:
                raise RuntimeError(
                    f'数据库结构号为 {stored_version}，当前版本要求 {SCHEMA_VERSION}。'
                    '请选择匹配的数据库或新的 data_dir。'
                )
            Base.metadata.create_all(bind = connection)
            for name in KEYWORD_INDEX_TABLES:
                connection.exec_driver_sql(
                    f'CREATE VIRTUAL TABLE {name} USING fts5(tokens, tokenize = "unicode61")'
                )
            connection.exec_driver_sql(f'PRAGMA user_version = {SCHEMA_VERSION}')

    @contextmanager
    def session(self, *, write: bool = False):
        """提交完整业务事务后释放会话，网络调用在事务外执行。"""
        with Session(bind = self.engine, expire_on_commit = False) as session:
            with session.begin():
                session.connection(execution_options = {'sqlite_write': write})
                yield session
            recipients = session.info.get('sync_recipients')
            if recipients and self.on_sync_commit is not None:
                self.on_sync_commit(recipients)
