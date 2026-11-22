"""使用每台设备的签名把会话和实际通信目标绑定。"""

import base64
import binascii
import hmac
import re
import time
from threading import Lock
from uuid import uuid4

from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec, utils
from cryptography.hazmat.primitives.serialization import load_der_public_key
from starlette.requests import HTTPConnection

from aichat.contract import SIGNED_SESSION_CAPABILITY as CAPABILITY
from aichat.modules.accounts import AccountError, Accounts
from aichat.storage.tables import DeviceSession



SIGNED_HEADERS = ('x-aichat-server', 'x-aichat-instance', 'x-aichat-session')
INPUT = re.compile(
    r'sig1=(\([^()]+\);created=(\d{1,12});nonce="([a-f0-9-]{36})";alg="ecdsa-p256-sha256")',
    flags = re.ASCII,
)
SIGNATURE = re.compile(r'sig1=:([A-Za-z0-9+/]{86}==):', flags = re.ASCII)
DIGEST = re.compile(r'sha-256=:([A-Za-z0-9+/]{43}=):', flags = re.ASCII)


def load_device_key(encoded: str) -> ec.EllipticCurvePublicKey:
    """登记与验证均采用 P-256 的 DER SubjectPublicKeyInfo。"""
    try:
        key = load_der_public_key(data = base64.b64decode(encoded, validate = True))
    except (ValueError, UnsupportedAlgorithm) as error:
        raise AccountError(message = '设备公钥无效') from error
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise AccountError(message = '设备公钥无效')
    return key


def validate_digest(connection: HTTPConnection, digest: bytes) -> None:
    """流式附件与普通 JSON 使用相同的正文摘要格式。"""
    expected = 'sha-256=:' + base64.b64encode(digest).decode('ascii') + ':'
    if not hmac.compare_digest(expected, connection.headers.get('content-digest', '')):
        raise AccountError(message = '请求内容校验失败', status = 400)


class SessionProof:
    """每次进程启动更新证明作用域，会话公钥仍随数据库保存。"""

    def __init__(self, *, accounts: Accounts, server_id: str) -> None:
        self.accounts = accounts
        self.server_id = server_id
        self.instance = str(uuid4())
        self.lock = Lock()
        self.nonces: dict[tuple[str, str], float] = {}
        self.prune_at = 0.0

    def check_target(self, *, server_id: str, instance: str) -> None:
        if server_id != self.server_id or instance != self.instance:
            raise AccountError(message = '服务器连接已变化', status = 409, code = 'server_instance')

    def authenticate(self, *, connection: HTTPConnection) -> DeviceSession:
        """校验请求目标、签名与时效，认证成功后一次性领取随机数。"""
        headers = connection.headers
        self.check_target(
            server_id = headers.get('x-aichat-server', ''),
            instance = headers.get('x-aichat-instance', ''),
        )
        session_id = headers.get('x-aichat-session', '')
        if len(session_id) != 36:
            raise AccountError(message = '请重新登录', status = 401)
        parsed = INPUT.fullmatch(headers.get('signature-input', ''))
        signed = SIGNATURE.fullmatch(headers.get('signature', ''))
        if parsed is None or signed is None:
            raise AccountError(message = '请重新登录', status = 401)
        params, timestamp, nonce = parsed.groups()
        created = int(timestamp)
        now = time.time()
        if not now - 90 < created <= now + 30:
            raise AccountError(message = '设备时间与服务器不一致', status = 400, code = 'device_time')

        scope = connection.scope
        method = scope.get('method', 'GET')
        target = scope['raw_path']
        if scope['query_string']:
            target += b'?' + scope['query_string']
        fields = [
            ('@method', method),
            ('@request-target', target.decode('ascii')),
            *((name, headers[name]) for name in SIGNED_HEADERS),
        ]
        if method in {'POST', 'PUT', 'PATCH'} or 'content-digest' in headers:
            digest = headers.get('content-digest', '')
            if not DIGEST.fullmatch(digest):
                raise AccountError(message = '请求缺少有效正文摘要')
            fields.append(('content-digest', digest))
        identifiers = ' '.join(f'"{name}"' for name, _ in fields)
        if not params.startswith(f'({identifiers});'):
            raise AccountError(message = '请求签名字段不匹配')
        fields.append(('@signature-params', params))
        message = '\n'.join(f'"{name}": {value}' for name, value in fields).encode('utf-8')
        device = self.accounts.device_session(session_id = session_id)
        key = load_device_key(encoded = device.public_key)
        try:
            value = base64.b64decode(signed[1], validate = True)
            signature = utils.encode_dss_signature(
                r = int.from_bytes(value[:32]), s = int.from_bytes(value[32:]),
            )
            key.verify(signature, message, ec.ECDSA(hashes.SHA256()))
        except (InvalidSignature, binascii.Error) as error:
            raise AccountError(message = '请重新登录', status = 401) from error
        self._take_nonce(session_id = session_id, nonce = nonce, expires = created + 90)
        return device

    def _take_nonce(self, *, session_id: str, nonce: str, expires: float) -> None:
        with self.lock:
            now = time.time()
            if now >= self.prune_at:
                self.nonces = {key: until for key, until in self.nonces.items() if until > now}
                self.prune_at = now + 1
            key = (session_id, nonce)
            if key in self.nonces or expires <= now:
                raise AccountError(message = '请求已经过期', status = 409, code = 'stale_proof')
            if len(self.nonces) >= 100_000:
                raise AccountError(message = '请求过多，请稍后再试', status = 429)
            self.nonces[key] = expires
