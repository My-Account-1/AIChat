"""统一解析供应商凭据与面向用户的鉴权错误。"""

import os
from dataclasses import dataclass, field
from typing import Literal

import httpx

from aichat.config import PLAIN_FORMATS, PARSED_FORMATS, Catalog, ServiceEntry, Settings


REASONS = {
    'missing': (424, '未配置供应商 API Key，请联系管理员'),
    'invalid': (424, '供应商 API Key 无效，请联系管理员'),
    'quota': (402, '供应商额度或余额不足，请联系管理员'),
    'rate_limited': (429, '供应商请求过于频繁，请稍后重试'),
}
INVALID_CODES = {'invalidapikey', 'invalid_api_key', 'invalid_api_key_error'}
QUOTA_CODES = {
    'insufficient_quota', 'insufficient_balance', 'allocationquota.freetieronly',
    'servicequotaexhausted', 'arrearage', 'accountarrearage', 'isv.out_of_service',
}


class CredentialFailure(Exception):
    """使用稳定的原因代号，避免把供应商响应内容传给用户。"""

    def __init__(self, *, reason: str):
        status, message = REASONS[reason]
        super().__init__(message)
        self.reason = reason
        self.status = status


@dataclass(frozen = True)
class BoundKey:
    """一次调用选定的凭据及可写入账本的公开标识。"""

    group: str | None
    source: Literal['account', 'default', 'unkeyed', 'shared_index']
    key: str | None = field(repr = False)

    @property
    def available(self) -> bool:
        return self.source == 'unkeyed' or self.key is not None

    def headers(self) -> dict[str, str]:
        if self.source == 'unkeyed':
            return {}
        if self.key is None:
            raise CredentialFailure(reason = 'missing')
        return {'Authorization': f'Bearer {self.key}'}

    def attribution(self) -> dict:
        return {'group': self.group, 'source': self.source}


class Credentials:
    """配置选择只看绑定关系，密钥异常时仍沿用原绑定。"""

    def __init__(self, *, settings: Settings):
        self.settings = settings
        self.accounts = {
            str(account_id): groups for account_id, groups in settings.credentials.accounts.items()
        }

    def bind(self, *, account_id: str, group: str | None) -> BoundKey:
        """只有该账号未绑定此组时才选择组默认凭据。"""
        if group is None:
            return BoundKey(group = None, source = 'unkeyed', key = None)
        groups = self.accounts.get(account_id, {})
        if group in groups:
            return BoundKey(group = group, source = 'account', key = os.getenv(groups[group]) or None)
        return BoundKey(group = group, source = 'default', key = os.getenv(group) or None)

    def shared_index(self) -> BoundKey:
        group = self.settings.credentials.shared_index_key_env
        return BoundKey(group = group, source = 'shared_index', key = (os.getenv(group) or None) if group else None)

    def catalog(self, *, account_id: str) -> Catalog:
        """只展示该账号已配置凭据的能力，以及无需凭据的本机服务。"""
        media = self.settings.media
        return Catalog(
            models = [
                ServiceEntry(id = model.id, name = model.name, capabilities = model.capabilities)
                for model in self.settings.models
                if self.bind(account_id = account_id, group = model.api_key_env).available
            ],
            speech_to_text = [
                ServiceEntry(id = item.id, name = item.name)
                for item in media.speech_to_text
                if self.bind(account_id = account_id, group = item.api_key_env).available
            ],
            text_to_speech = [
                ServiceEntry(id = item.id, name = item.name, voices = item.voices)
                for item in media.text_to_speech
                if self.bind(account_id = account_id, group = item.api_key_env).available
            ],
            media_limits = {
                'image_bytes': media.image_bytes,
                'file_bytes': media.file_bytes,
                'voice_bytes': media.voice_bytes,
                'voice_seconds': media.voice_seconds,
                'file_formats': sorted(PARSED_FORMATS | PLAIN_FORMATS),
            },
        )


async def check_response(*, response: httpx.Response) -> None:
    """供应商显式的额度错误优先于通用 HTTP 限流状态。"""
    code = ''
    if response.status_code in (400, 401, 402, 403, 429):
        await response.aread()
        try:
            payload = response.json()
        except ValueError:
            payload = None
        if isinstance(payload, dict):
            detail = payload.get('error')
            raw = (detail.get('code') if isinstance(detail, dict) else None) or payload.get('code')
            code = str(raw).casefold()
    if response.status_code == 401 or code in INVALID_CODES:
        raise CredentialFailure(reason = 'invalid')
    if response.status_code == 402 or code in QUOTA_CODES:
        raise CredentialFailure(reason = 'quota')
    if response.status_code == 429:
        raise CredentialFailure(reason = 'rate_limited')
    response.raise_for_status()
