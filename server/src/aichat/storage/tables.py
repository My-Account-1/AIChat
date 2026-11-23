"""持久实体；请求与模型输出由各自的 Pydantic 数据类校验。"""

from enum import StrEnum

from sqlalchemy import JSON, ForeignKey, Index, UniqueConstraint
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column


class Base(DeclarativeBase):
    """业务实体共享元数据，数据库创建集中执行。"""


class ServerIdentity(Base):
    """随部署数据保存的稳定服务器身份。"""

    __tablename__ = 'metadata'
    key: Mapped[str] = mapped_column(primary_key = True)
    value: Mapped[str]


class Account(Base):
    """具备登录能力的个人账号。"""

    __tablename__ = 'accounts'
    id: Mapped[str] = mapped_column(primary_key = True)
    username: Mapped[str] = mapped_column(unique = True)
    password_hash: Mapped[str]
    nickname: Mapped[str]
    avatar: Mapped[str | None]
    avatar_id: Mapped[str | None] = mapped_column(ForeignKey('shared_avatars.id'))
    timezone: Mapped[str]
    created_at: Mapped[str]
    login_failures: Mapped[int] = mapped_column(default = 0)
    locked_until: Mapped[float] = mapped_column(default = 0)


class DeviceSession(Base):
    """按设备独立撤销的会话及验证公钥。"""

    __tablename__ = 'sessions'
    __table_args__ = (UniqueConstraint('account_id', 'device_id'),)
    id: Mapped[str] = mapped_column(primary_key = True)
    public_key: Mapped[str]
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    device_id: Mapped[str]
    expires_at: Mapped[float]


class SyncEvent(Base):
    """账号收件流保留有限时段，聊天消息只记录原文标识。"""

    __tablename__ = 'events'
    __table_args__ = (
        Index('events_account_seq', 'account_id', 'seq'),
        Index('events_created_at', 'created_at', 'seq'),
        {'sqlite_autoincrement': True},
    )
    seq: Mapped[int] = mapped_column(primary_key = True, autoincrement = True)
    id: Mapped[str] = mapped_column(unique = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    kind: Mapped[str]
    entity_id: Mapped[str]
    payload: Mapped[dict] = mapped_column(JSON)
    created_at: Mapped[str]


class SyncProjection(Base):
    """保存账号各项资料的最新投影，独立于增量保留时长。"""

    __tablename__ = 'sync_projections'
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'), primary_key = True)
    family: Mapped[str] = mapped_column(primary_key = True)
    entity_id: Mapped[str] = mapped_column(primary_key = True)
    seq: Mapped[int]
    id: Mapped[str]
    kind: Mapped[str]
    payload: Mapped[dict] = mapped_column(JSON)
    created_at: Mapped[str]


class SyncFloor(Base):
    """最旧可继续增量的账号游标。"""

    __tablename__ = 'sync_floors'
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'), primary_key = True)
    seq: Mapped[int]


class RolePreset(Base):
    """预填卡片，已有角色不引用其可变配置。"""

    __tablename__ = 'role_presets'
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    config: Mapped[dict] = mapped_column(JSON)
    updated_at: Mapped[str]


class AccountDefaults(Base):
    """新角色的模型预填选项。"""

    __tablename__ = 'account_defaults'
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'), primary_key = True)
    config: Mapped[dict] = mapped_column(JSON)


class Role(Base):
    """角色身份与用户联系状态分别保存。"""

    __tablename__ = 'roles'
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'), index = True)
    conversation_id: Mapped[str] = mapped_column(unique = True)
    config: Mapped[dict] = mapped_column(JSON)
    remark: Mapped[str] = mapped_column(default = '')
    avatar_id: Mapped[str | None] = mapped_column(ForeignKey('shared_avatars.id'))
    memory_revision: Mapped[int] = mapped_column(default = 0)
    state: Mapped[str] = mapped_column(default = 'active')
    added_at: Mapped[str]
    revoked_at: Mapped[str | None]
    confirmation_id: Mapped[str | None]
    confirmation_after: Mapped[float | None]


class RoleName(Base):
    """保留曾用昵称，与消息发送时名称共同提供身份线索。"""

    __tablename__ = 'role_names'
    id: Mapped[int] = mapped_column(primary_key = True, autoincrement = True)
    role_id: Mapped[str] = mapped_column(ForeignKey('roles.id'))
    name: Mapped[str]
    recorded_at: Mapped[str]


class ConversationKind(StrEnum):
    """会话种类决定参与者授权和角色能力。"""

    PRIVATE = 'private'
    GROUP = 'group'
    HUMAN = 'human'
    SHARED = 'shared'


class Conversation(Base):
    """个人会话保存所属账号，真人私聊通过同 ID 的成员授权。"""

    __tablename__ = 'conversations'
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    kind: Mapped[str]
    role_id: Mapped[str | None] = mapped_column(ForeignKey('roles.id'), unique = True)
    read_seq: Mapped[int] = mapped_column(default = 0)
    failed_task_id: Mapped[str | None]


class Message(Base):
    """只有正式发布内容进入聊天事实；处理归属单独记录。"""

    __tablename__ = 'messages'
    __table_args__ = (
        UniqueConstraint('task_id', 'generation', 'bubble_index'),
        Index('messages_conversation_seq', 'conversation_id', 'seq'),
        {'sqlite_autoincrement': True},
    )
    seq: Mapped[int] = mapped_column(primary_key = True, autoincrement = True)
    id: Mapped[str] = mapped_column(unique = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    conversation_id: Mapped[str] = mapped_column(ForeignKey('conversations.id'))
    sender_id: Mapped[str]
    sender_kind: Mapped[str]
    sender_name: Mapped[str]
    kind: Mapped[str] = mapped_column(default = 'text')
    nudge_target_id: Mapped[str | None]
    text: Mapped[str]
    created_at: Mapped[str]
    received_at: Mapped[float]
    task_id: Mapped[str | None]
    generation: Mapped[int | None]
    bubble_index: Mapped[int | None]
    handled_by: Mapped[str | None]


RUNNING_REPLY_STATES = ('preparing', 'replying', 'publishing')
OPEN_REPLY_STATES = ('queued', *RUNNING_REPLY_STATES)


class ReplyTask(Base):
    """同一角色可跨会话排队，配置在实际开始时取快照。"""

    __tablename__ = 'reply_tasks'
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    role_id: Mapped[str] = mapped_column(ForeignKey('roles.id'))
    conversation_id: Mapped[str | None] = mapped_column(ForeignKey('conversations.id'))
    status: Mapped[str]
    created_at: Mapped[float]
    config_snapshot: Mapped[dict | None] = mapped_column(JSON(none_as_null = True))
    generation: Mapped[int] = mapped_column(default = 0)
    input_until: Mapped[int] = mapped_column(default = 0)
    observed_until: Mapped[int] = mapped_column(default = 0)
    protect_first: Mapped[bool] = mapped_column(default = False)
    manual_retry: Mapped[bool] = mapped_column(default = False)
    wake_id: Mapped[str | None]
    trigger: Mapped[dict | None] = mapped_column(JSON(none_as_null = True))
    autonomous: Mapped[bool | None]
    scene: Mapped[str | None]
    activity_kind: Mapped[str | None]
    activity_after: Mapped[float] = mapped_column(default = 0)
    claim_after: Mapped[float | None] = mapped_column(default = 0)
    quiet_gate: Mapped[dict | None] = mapped_column(JSON(none_as_null = True))
    error: Mapped[str | None]


Index(
    'one_active_role_conversation_task',
    ReplyTask.role_id,
    ReplyTask.conversation_id,
    unique = True,
    sqlite_where = ReplyTask.status.in_(OPEN_REPLY_STATES),
)
Index(
    'one_running_role_task',
    ReplyTask.role_id,
    unique = True,
    sqlite_where = ReplyTask.status.in_(RUNNING_REPLY_STATES),
)

Index(
    'one_open_moments_task',
    ReplyTask.role_id,
    unique = True,
    sqlite_where = (ReplyTask.scene == 'moments') & ReplyTask.status.in_(OPEN_REPLY_STATES),
)


class ReplyRound(Base):
    """准备资料、草稿和发布进度按生成轮次分开保存。"""

    __tablename__ = 'reply_rounds'
    task_id: Mapped[str] = mapped_column(ForeignKey('reply_tasks.id'), primary_key = True)
    generation: Mapped[int] = mapped_column(primary_key = True)
    context: Mapped[dict] = mapped_column(JSON)
    preparation: Mapped[str | None]
    reply: Mapped[dict | None] = mapped_column(JSON)
    published: Mapped[int] = mapped_column(default = 0)


class TaskInput(Base):
    """记录实际进入每轮输入的原始消息。"""

    __tablename__ = 'task_inputs'
    task_id: Mapped[str] = mapped_column(ForeignKey('reply_tasks.id'), primary_key = True)
    generation: Mapped[int] = mapped_column(primary_key = True)
    message_id: Mapped[str] = mapped_column(primary_key = True)


class ModelCall(Base):
    """保存原始调用、用量与计费时价格，重启中的在途结果可标记不确定。"""

    __tablename__ = 'model_calls'
    __table_args__ = (Index('model_calls_account_created', 'account_id', 'created_at'),)
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    task_id: Mapped[str] = mapped_column(ForeignKey('reply_tasks.id'))
    autonomous_scene: Mapped[str | None]
    stage: Mapped[str]
    model_id: Mapped[str]
    model_snapshot: Mapped[dict] = mapped_column(JSON)
    request: Mapped[dict] = mapped_column(JSON)
    response: Mapped[dict | None] = mapped_column(JSON)
    usage: Mapped[dict | None] = mapped_column(JSON)
    status: Mapped[str]
    estimated_cost: Mapped[str | None]
    created_at: Mapped[str]
    error: Mapped[str | None]


class Appointment(Base):
    """私聊、群成员预约及群默认检查占同一类持久位置。"""

    __tablename__ = 'appointments'
    __table_args__ = (Index('appointments_status_due', 'status', 'due_at'),)
    id: Mapped[str] = mapped_column(primary_key = True)
    account_id: Mapped[str] = mapped_column(ForeignKey('accounts.id'))
    role_id: Mapped[str | None] = mapped_column(ForeignKey('roles.id'))
    conversation_id: Mapped[str] = mapped_column(ForeignKey('conversations.id'))
    task_id: Mapped[str | None] = mapped_column(ForeignKey('reply_tasks.id'))
    decision: Mapped[dict] = mapped_column(JSON)
    intent_revision: Mapped[int | None]
    due_at: Mapped[float | None]
    deferred_until: Mapped[float] = mapped_column(default = 0)
    status: Mapped[str]
