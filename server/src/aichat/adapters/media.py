"""语音与文件解析供应商的 HTTP 协议。"""

import struct
from pathlib import Path
from sys import float_info
from typing import BinaryIO

import httpx

from aichat.adapters.credentials import BoundKey, check_response
from aichat.config import ModelService, SpeechService


class MediaFailure(Exception):
    """供应商未返回可用的媒体结果。"""


def _open_media(*, path: Path, message: str) -> BinaryIO:
    """将本地媒体打开失败转为 MediaFailure，沿用现有失败结算。"""
    try:
        return path.open(mode = 'rb')
    except OSError as error:
        raise MediaFailure(message) from error


def normalize_wav(*, wav: bytes) -> bytes:
    """流式 WAV 头可能使用占位长度，以实际接收的字节确定长度。"""
    if len(wav) < 44 or wav[:4] != b'RIFF' or wav[8:12] != b'WAVE':
        raise MediaFailure('合成结果不是 WAV 音频')
    offset = 12
    while offset + 8 <= len(wav):
        size = struct.unpack_from('<I', wav, offset + 4)[0]
        if wav[offset : offset + 4] == b'data':
            output = bytearray(wav)
            struct.pack_into('<I', output, 4, len(wav) - 8)
            if size in (0, 0xFFFFFFFF, 0x7FFFFFFF) or offset + 8 + size > len(wav):
                struct.pack_into('<I', output, offset + 4, len(wav) - offset - 8)
            return bytes(output)
        offset += 8 + size + size % 2
    raise MediaFailure('合成结果缺少音频数据')


class MediaGateway:
    """同一业务可切换 DeepSeek 语音或本机兼容端点。"""

    def __init__(self, *, client: httpx.AsyncClient):
        self.client = client

    async def transcribe(self, *, service: SpeechService, path: Path, key: BoundKey) -> dict:
        deepseek = service.protocol == 'deepseek'
        with _open_media(path = path, message = '无法读取本地语音文件') as audio:
            response = await self.client.post(
                url = service.base_url.rstrip('/')
                + ('/v1/tools/asr' if deepseek else '/audio/transcriptions'),
                headers = key.headers(),
                data = None if deepseek else {'model': service.model},
                files = {'file': ('recording.wav', audio, 'audio/wav')},
            )
        await check_response(response = response)
        value = response.json()
        if not isinstance(value, dict) or not isinstance(value.get('text'), str):
            raise MediaFailure('语音识别响应缺少文本')
        duration = value.get('duration_ms')
        if not (type(duration) in (int, float) and 0 < duration <= float_info.max):
            value.pop('duration_ms', None)
        return value

    async def synthesize(
        self, *, service: SpeechService, voice: str, text: str, limit: int, key: BoundKey
    ) -> bytes:
        deepseek = service.protocol == 'deepseek'
        payload = (
            {'text': text, 'voice_id': voice, 'format': 'wav', 'filter_markdown': False}
            if deepseek
            else {'model': service.model, 'voice': voice, 'input': text, 'response_format': 'wav'}
        )
        wav = bytearray()
        async with self.client.stream(
            method = 'POST',
            url = service.base_url.rstrip('/') + ('/v1/tools/tts' if deepseek else '/audio/speech'),
            headers = key.headers(),
            json = payload,
        ) as response:
            await check_response(response = response)
            async for chunk in response.aiter_bytes():
                wav.extend(chunk)
                if len(wav) > limit:
                    raise MediaFailure('合成语音超过大小限制')
        return normalize_wav(wav = wav)

    async def upload_document(
        self, *, model: ModelService, path: Path, name: str, mime: str, purpose: str, key: BoundKey
    ) -> dict:
        with _open_media(path = path, message = '无法读取本地文件') as document:
            response = await self.client.post(
                url = model.base_url.rstrip('/') + '/files',
                headers = key.headers(),
                data = {'purpose': purpose},
                files = {'file': (name, document, mime)},
            )
        await check_response(response = response)
        value = response.json()
        if not isinstance(value, dict) or not isinstance(value.get('id'), str):
            raise MediaFailure('文件解析响应缺少文件标识')
        return value

    async def release_document(self, *, model: ModelService, file_id: str, key: BoundKey) -> None:
        response = await self.client.delete(
            url = model.base_url.rstrip('/') + '/files/' + file_id,
            headers = key.headers(),
        )
        if response.status_code != 404:
            await check_response(response = response)
