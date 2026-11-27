"""附件在长期记忆中的文字表示。"""

import json


def render_memory_body(
    text: str, kind: str, name: str, description: str, tags: list[str] | str, media_text: str | None,
) -> str:
    """原文、关键词和片段使用同一份附件文字。"""
    if kind == 'file':
        content = f'[文件：{name}]'
    elif kind == 'sticker':
        labels = json.loads(s = tags) if isinstance(tags, str) else tags
        content = '[表情] ' + ' '.join([description, *labels]).strip()
    else:
        prefix = '[图片]' if kind == 'image' else '[语音]'
        content = prefix + ' ' + (media_text or '')
    return '\n'.join(part.strip() for part in (text, content) if part.strip())
