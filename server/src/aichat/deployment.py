"""根据运行配置生成带相同上限与路由范围的代理站点。"""

import re

from aichat.config import Settings


def caddy_site(*, settings: Settings, site: str) -> str:
    """编码路径保留到回源，站点只负责体积限制和代理。"""
    if re.fullmatch(r'(?:https?://)?[a-zA-Z0-9.-]+(?::[0-9]+)?', site) is None:
        raise ValueError('Caddy 站点应使用主机名或主机名与端口')
    server, media = settings.server, settings.media
    host = {'0.0.0.0': '127.0.0.1', '::': '::1'}.get(server.host, server.host)
    upstream = f'[{host}]' if ':' in host else host
    body = [
        f'request_body {server.path_prefix}/v1/assets/* {{',
        f'\tmax_size {max(media.file_bytes, media.image_bytes, media.voice_bytes)}',
        '}',
        f'reverse_proxy {upstream}:{server.port}',
    ]
    if server.path_prefix:
        body = [f'handle {server.path_prefix}/* {{', *('\t' + line for line in body), '}']
    return '\n'.join([f'{site} {{', *('\t' + line for line in body), '}'])
