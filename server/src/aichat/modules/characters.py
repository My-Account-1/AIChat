"""角色身份、用户联系与可复用预设。"""

import time

from pydantic import ValidationError
from uuid import uuid4

from sqlalchemy import select, update
from sqlalchemy.orm import Session

from aichat.adapters.credentials import Credentials
from aichat.modules.accounts import AccountError, store_avatar
from aichat.modules.creation import check_creation_content, creation_fingerprint
from aichat.modules.groups.shared import SharedGroups
from aichat.modules.moments.store import Moments
from aichat.modules.groups.relations import remove_revoked, shared_groups
from aichat.modules.schemas import RoleConfig, RolePatch, RoleRemark, RoleWrite
from aichat.modules.chat.conversations import ChatStore, now_text
from aichat.config import Catalog, Settings
from aichat.contract import SyncKind
from aichat.storage.database import Database
from aichat.modules.sync import AVATAR_ATTACHED, current_projection, emit, projection_value
from aichat.storage.shared_groups import SharedAvatar, avatar_contents
from aichat.storage.tables import (
    Account, AccountDefaults, Conversation, ConversationKind, ReplyTask, Role, RoleName, RolePreset, SyncProjection,
)


def require_role(*, session: Session, account_id: str, role_id: str) -> Role:
    """归属检查位于服务端查询，适用于所有角色入口。"""
    role = session.scalar(
        statement = select(Role).where(Role.account_id == account_id, Role.id == role_id)
    )
    if role is None:
        raise AccountError(message = '联系人不存在', status = 404)
    return role


def role_payload(*, session: Session, role: Role) -> dict:
    return {
        'id': role.id,
        'conversation_id': role.conversation_id,
        'config': role.config,
        'avatar_id': role.avatar_id,
        'remark': role.remark,
        'state': role.state,
        'added_at': role.added_at,
        'revoked_at': role.revoked_at,
        'common_group_count': len(shared_groups(session = session, role_id = role.id)),
        'aliases': list(
            session.scalars(
                statement = select(RoleName.name).where(RoleName.role_id == role.id).distinct()
            )
        ),
    }


def preset_payload(preset: RolePreset) -> dict:
    return {'id': preset.id, 'config': preset.config, 'avatar_id': preset.avatar_id}


def character_receipt(*, session: Session, value: dict) -> dict:
    """直接读取和确认回执附上当前头像，供客户端立即保存。"""
    avatar_id = value['avatar_id']
    if avatar_id is None:
        return value
    return value | {'character_avatars': avatar_contents(session = session, ids = [avatar_id])}


class Characters:
    """创建时复制配置，生命周期变化通过聊天 Interface 原子生效。"""

    def __init__(
        self, *, database: Database, settings: Settings, credentials: Credentials, chat: ChatStore,
        shared_groups: SharedGroups | None = None,
    ) -> None:
        self.database = database
        self.settings = settings
        self.credentials = credentials
        self.chat = chat
        self.shared = shared_groups
        self.moments = Moments(database = database)

    def catalog(self, *, account_id: str) -> Catalog:
        return self.credentials.catalog(account_id = account_id)

    def validate_config(
        self, *, account_id: str, config: RoleConfig, changed: set[str] | None = None,
    ) -> None:
        """新增配置验证全部选择，局部编辑验证本次变更涉及的服务。"""
        selected = RoleConfig.model_fields.keys() if changed is None else changed
        catalog = self.catalog(account_id = account_id)
        models = {model.id: model for model in catalog.models}
        for field in ('prepare_model', 'reply_model'):
            if field in selected and getattr(config, field) not in models:
                raise AccountError(message = '请选择服务器提供的模型')
        for field, capability, description in (
            ('search_enabled', 'search', '联网搜索'),
            ('read_url_enabled', 'read_url', '网址阅读'),
            ('file_reading', 'files', '文件解析'),
        ):
            if ('prepare_model' in selected or field in selected) and getattr(config, field):
                model = models.get(config.prepare_model)
                if model is None or capability not in model.capabilities:
                    raise AccountError(message = f'准备模型未提供{description}')
        if (
            'stt_service' in selected
            and config.stt_service
            and config.stt_service not in {service.id for service in catalog.speech_to_text}
        ):
            raise AccountError(message = '请选择可用的语音识别服务')
        if selected & {'tts_service', 'tts_voice'}:
            if config.tts_service:
                service = next((item for item in catalog.text_to_speech if item.id == config.tts_service), None)
                if service is None or config.tts_voice not in service.voices:
                    raise AccountError(message = '请选择可用的语音合成服务和声音')
            elif config.tts_voice:
                raise AccountError(message = '请先选择语音合成服务')

    def defaults(self, *, account_id: str) -> dict:
        with self.database.session() as session:
            return current_projection(
                session = session,
                account_id = account_id,
                kind = SyncKind.DEFAULTS,
                entity_id = account_id,
                fallback = self.base_defaults(account_id = account_id),
            )

    def base_defaults(self, *, account_id: str) -> dict:
        """未配置模型组合时，使用本账号可用目录中的首个模型。"""
        models = self.catalog(account_id = account_id).models
        first = models[0].id if models else ''
        return projection_value(
            kind = SyncKind.DEFAULTS,
            payload = {'id': account_id, 'prepare_model': first, 'reply_model': first},
            seq = 0,
        )

    def save_defaults(self, *, account_id: str, prepare_model: str, reply_model: str) -> dict:
        self.validate_config(
            account_id = account_id,
            config = RoleConfig(
                nickname = '默认',
                persona = '默认',
                prepare_model = prepare_model,
                reply_model = reply_model,
            )
        )
        config = {'prepare_model': prepare_model, 'reply_model': reply_model}
        with self.database.session(write = True) as session:
            session.merge(instance = AccountDefaults(account_id = account_id, config = config))
            return emit(
                session = session,
                account_id = account_id,
                kind = 'defaults.upsert',
                entity_id = account_id,
                payload = config | {'id': account_id},
            )

    def list_roles(self, *, account_id: str) -> dict:
        with self.database.session() as session:
            roles = [
                role_payload(session = session, role = role)
                for role in session.scalars(
                    statement = select(Role)
                    .where(Role.account_id == account_id)
                    .order_by(Role.added_at)
                )
            ]
            return {
                'roles': roles,
                'character_avatars': avatar_contents(session = session, ids = (row['avatar_id'] for row in roles)),
            }

    def get(self, *, account_id: str, role_id: str) -> dict:
        with self.database.session() as session:
            role = require_role(session = session, account_id = account_id, role_id = role_id)
            return character_receipt(session = session, value = role_payload(session = session, role = role))

    def create(self, *, account_id: str, value: RoleWrite, role_id: str | None = None) -> dict:
        """按首次提交创建角色和私聊，原样重试返回同一角色。"""
        role_id = role_id or str(uuid4())
        config = value.config.model_dump()
        fingerprint = creation_fingerprint(content = {'config': config, 'remark': value.remark})
        with self.database.session(write = True) as session:
            existing = session.get(entity = Role, ident = role_id)
            if existing is not None:
                if existing.account_id != account_id:
                    raise AccountError(message = '角色标识已使用', status = 409)
                check_creation_content(
                    saved = existing.creation_fingerprint,
                    requested = fingerprint,
                    edit_location = '联系人列表',
                )
                return self._confirmed_role(session = session, role = existing)
            if session.get(entity = Account, ident = role_id) is not None:
                raise AccountError(message = '角色标识已使用', status = 409)
            self.validate_config(account_id = account_id, config = value.config)
            conversation_id = str(uuid4())
            role = Role(
                id = role_id,
                account_id = account_id,
                conversation_id = conversation_id,
                config = value.config.model_dump(exclude = {'avatar'}),
                creation_fingerprint = fingerprint,
                remark = value.remark,
                avatar_id = store_avatar(session = session, avatar = value.config.avatar),
                added_at = now_text(),
            )
            session.add(instance = role)
            session.flush()
            session.add(
                instance = RoleName(
                    role_id = role_id, name = value.config.nickname, recorded_at = now_text()
                )
            )
            session.add(
                instance = Conversation(
                    id = conversation_id, account_id = account_id, kind = ConversationKind.PRIVATE, role_id = role_id,
                )
            )
            return self._publish_change(session = session, role = role, avatar_attached = True)

    def update(self, *, account_id: str, role_id: str, value: RolePatch) -> dict:
        """替换本次编辑的字段，其余字段沿用事务内的当前值。"""
        with self.database.session(write = True) as session:
            role = require_role(session = session, account_id = account_id, role_id = role_id)
            if role.state == 'revoked':
                raise AccountError(message = '该账号已注销', status = 410)
            changes = {}
            for key, edit in value.config.items():
                if key == 'avatar' and role.avatar_id is not None:
                    current = session.get(entity = SharedAvatar, ident = role.avatar_id).data
                else:
                    current = role.config.get(key)
                if current == edit.value:
                    continue
                if current != edit.before:
                    raise AccountError(message = '角色配置已更新，请重新打开后再编辑', status = 409)
                changes[key] = edit.value
            if not changes:
                return self._confirmed_role(session = session, role = role)
            try:
                config = RoleConfig.model_validate(role.config | changes)
            except ValidationError as error:
                raise AccountError(message = '请检查角色配置') from error
            self.validate_config(account_id = account_id, config = config, changed = set(changes))
            if 'nickname' in changes:
                session.add(instance = RoleName(
                    role_id = role_id, name = config.nickname, recorded_at = now_text(),
                ))
            if 'avatar' in changes:
                role.avatar_id = store_avatar(session = session, avatar = config.avatar)
            role.config = config.model_dump(exclude = {'avatar'})
            session.execute(statement = update(ReplyTask).where(
                ReplyTask.role_id == role.id, ReplyTask.status == 'queued',
            ).values(claim_after = 0))
            if changes.keys() & {'nickname', 'avatar'} and self.shared:
                self.shared.role_changed(session = session, role = role)
            return self._publish_change(session = session, role = role, avatar_attached = 'avatar' in changes)

    def remark(self, *, account_id: str, role_id: str, value: RoleRemark) -> dict:
        """更新备注，保留角色身份和模型配置。"""
        with self.database.session(write = True) as session:
            role = require_role(session = session, account_id = account_id, role_id = role_id)
            if role.state == 'revoked':
                raise AccountError(message = '该账号已注销', status = 410)
            if role.remark == value.remark:
                return self._confirmed_role(session = session, role = role)
            if role.remark != value.before:
                raise AccountError(message = '备注已更新，请重新打开后再编辑', status = 409)
            role.remark = value.remark
            return self._publish_change(session = session, role = role)

    def _confirmed_role(self, *, session: Session, role: Role) -> dict:
        value = current_projection(
            session = session, account_id = role.account_id, kind = SyncKind.ROLE, entity_id = role.id,
        )
        return character_receipt(session = session, value = value)

    def _emit_role(self, *, session: Session, role: Role, avatar_attached: bool = False) -> dict:
        value = emit(
            session = session,
            account_id = role.account_id,
            kind = 'role.upsert',
            entity_id = role.id,
            payload = role_payload(session = session, role = role),
            event_fields = {AVATAR_ATTACHED: True} if avatar_attached and role.avatar_id is not None else None,
        )
        return character_receipt(session = session, value = value)

    def _publish_change(self, *, session: Session, role: Role, avatar_attached: bool = False) -> dict:
        result = self._emit_role(session = session, role = role, avatar_attached = avatar_attached)
        self.chat.emit_conversation(session = session, conversation_id = role.conversation_id)
        return result

    def set_state(
        self, *, account_id: str, role_id: str, state: str, confirmation_id: str | None = None
    ) -> dict:
        with self.database.session(write = True) as session:
            role = require_role(session = session, account_id = account_id, role_id = role_id)
            if role.state == 'revoked':
                raise AccountError(message = '该账号已注销', status = 410)
            if state == 'revoked':
                if confirmation_id != role.confirmation_id or role.confirmation_after is None:
                    raise AccountError(message = '请先确认注销', status = 409)
                if time.time() < role.confirmation_after:
                    raise AccountError(message = '请等待确认倒计时结束', status = 409)
            with self.moments.role_change(session = session, role = role):
                role.state = state
                role.revoked_at = now_text() if state == 'revoked' else None
                role.confirmation_id = None
                role.confirmation_after = None
                self.chat.relationship_changed(session = session, role = role)
                if state == 'revoked':
                    remove_revoked(session = session, role = role, chat = self.chat)
                    if self.shared:
                        self.shared.role_changed(session = session, role = role)
            return self._emit_role(session = session, role = role)

    def request_revocation(self, *, account_id: str, role_id: str) -> dict:
        token = str(uuid4())
        ready = time.time() + self.settings.chat.revocation_wait_seconds
        with self.database.session(write = True) as session:
            role = require_role(session = session, account_id = account_id, role_id = role_id)
            if role.state == 'revoked':
                raise AccountError(message = '该账号已注销', status = 410)
            role.confirmation_id = token
            role.confirmation_after = ready
        return {
            'confirmation_id': token,
            'wait_seconds': self.settings.chat.revocation_wait_seconds,
        }

    def presets(self, *, account_id: str) -> dict:
        with self.database.session() as session:
            presets = [
                preset_payload(row)
                for row in session.scalars(
                    statement = select(RolePreset)
                    .where(RolePreset.account_id == account_id)
                    .order_by(RolePreset.updated_at.desc())
                )
            ]
            return {
                'presets': presets,
                'character_avatars': avatar_contents(session = session, ids = (row['avatar_id'] for row in presets)),
            }

    def save_preset(
        self,
        *,
        account_id: str,
        config: RoleConfig,
        preset_id: str | None = None,
        create_id: str | None = None,
    ) -> dict:
        """发布新卡片或修改已有卡片，原样重试返回同一张卡片。"""
        configuration = config.model_dump()
        with self.database.session(write = True) as session:
            if create_id is not None:
                existing = session.get(entity = RolePreset, ident = create_id)
                if existing is not None:
                    if existing.account_id != account_id:
                        raise AccountError(message = '预设标识已使用', status = 409)
                    check_creation_content(
                        saved = existing.creation_fingerprint,
                        requested = creation_fingerprint(content = configuration),
                        edit_location = '角色预设列表',
                    )
                    value = current_projection(
                        session = session, account_id = account_id, kind = SyncKind.PRESET, entity_id = existing.id,
                    )
                    return character_receipt(session = session, value = value)
                marker = self._preset_marker(session = session, account_id = account_id, preset_id = create_id)
                if marker is not None:
                    raise AccountError(message = '该预设已删除', status = 409)
            self.validate_config(account_id = account_id, config = config)
            if preset_id is None:
                preset = RolePreset(
                    id = create_id or str(uuid4()),
                    account_id = account_id,
                    config = config.model_dump(exclude = {'avatar'}),
                    creation_fingerprint = creation_fingerprint(content = configuration),
                    updated_at = now_text(),
                )
                session.add(instance = preset)
            else:
                preset = session.scalar(
                    statement = select(RolePreset).where(
                        RolePreset.account_id == account_id, RolePreset.id == preset_id
                    )
                )
                if preset is None:
                    raise AccountError(message = '预设不存在', status = 404)
                preset.config = config.model_dump(exclude = {'avatar'})
                preset.updated_at = now_text()
            previous_avatar = preset.avatar_id
            preset.avatar_id = store_avatar(session = session, avatar = config.avatar)
            avatar_attached = preset.avatar_id is not None and preset.avatar_id != previous_avatar
            value = emit(
                session = session,
                account_id = account_id,
                kind = 'preset.upsert',
                entity_id = preset.id,
                payload = preset_payload(preset),
                event_fields = {AVATAR_ATTACHED: True} if avatar_attached else None,
            )
            return character_receipt(session = session, value = value)

    def _preset_marker(self, *, session: Session, account_id: str, preset_id: str) -> SyncProjection | None:
        marker = session.get(entity = SyncProjection, ident = (account_id, SyncKind.PRESET.family, preset_id))
        return marker if marker is not None and marker.kind == SyncKind.PRESET_DELETED else None

    def delete_preset(self, *, account_id: str, preset_id: str) -> dict:
        """重复删除返回已提交的删除版本。"""
        with self.database.session(write = True) as session:
            preset = session.scalar(
                statement = select(RolePreset).where(
                    RolePreset.account_id == account_id, RolePreset.id == preset_id
                )
            )
            if preset is None:
                marker = self._preset_marker(session = session, account_id = account_id, preset_id = preset_id)
                if marker is None:
                    raise AccountError(message = '预设不存在', status = 404)
                return projection_value(kind = SyncKind.PRESET_DELETED, payload = marker.payload, seq = marker.seq)
            session.delete(instance = preset)
            return emit(
                session = session,
                account_id = account_id,
                kind = 'preset.deleted',
                entity_id = preset_id,
                payload = {'id': preset_id},
            )
