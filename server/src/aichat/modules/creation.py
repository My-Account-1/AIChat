"""核对重试是否仍对应首次创建的内容。"""

import json
from hashlib import sha256

from aichat.modules.accounts import AccountError


def creation_fingerprint(*, content: dict) -> str:
    """使用规范化内容比较创建请求，避免复制整份配置。"""
    canonical = json.dumps(obj = content, sort_keys = True, separators = (',', ':'))
    return sha256(canonical.encode()).hexdigest()


def check_creation_content(*, saved: str, requested: str, edit_location: str) -> None:
    """已创建的对象只能通过各自的编辑入口修改。"""
    if saved != requested:
        raise AccountError(
            message = f'已按首次提交创建，请在{edit_location}打开已有条目修改',
            status = 409,
            code = 'creation_content_changed',
        )
