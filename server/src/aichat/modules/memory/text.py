"""片段的文本区间、中文词项与上下文预算。"""

import logging
import re
import unicodedata
from bisect import bisect_left
from dataclasses import dataclass
from datetime import datetime
from functools import lru_cache

import jieba

jieba.setLogLevel(logging.WARNING)
WORDS = re.compile(r'[^\W_]+', flags = re.UNICODE)
HAN = re.compile(r'[\u3400-\u9fff]')
STOPS = {
    '我',
    '你',
    '我们',
    '你们',
    '它',
    '了',
    '的',
    '是',
    '吗',
    '呢',
    '和',
    '什么',
    '之前',
    '有没有',
}


def normalize(text: str) -> str:
    return ' '.join(unicodedata.normalize('NFKC', text).split())


def keyword_excerpt(*, body: str, query: str) -> str | None:
    """以匹配位置为中心截取一小段文字，保留可读的大小写。"""
    value = unicodedata.normalize('NFKC', body)
    folded = value.casefold()
    term = unicodedata.normalize('NFKC', query.strip()).casefold()
    match = folded.find(term)
    if match < 0:
        return None
    start = max(0, match - 24)
    end = min(len(folded), max(match + len(term) + 52, start + 76))
    if len(folded) != len(value):
        folded_ends = []
        length = 0
        for character in value:
            length += len(character.casefold())
            folded_ends.append(length)
        start = bisect_left(folded_ends, start + 1)
        end = bisect_left(folded_ends, end) + 1
    return ('…' if start else '') + value[start:end] + ('…' if end < len(value) else '')


def units(text: str) -> int:
    """以四分之一 token 为单位计普通字符，宽字符按一 token。"""
    return sum(1 if char.isascii() else 4 for char in text)


@lru_cache(maxsize = 256)
def terms(text: str) -> tuple[str, ...]:
    """保留中文词和词内双字，便于匹配短词和未登录词。"""
    result = []
    for word in jieba.cut(text.casefold(), HMM = False):
        for token in WORDS.findall(word):
            if token in STOPS:
                continue
            result.append(token)
            if len(token) > 2 and all(HAN.fullmatch(char) for char in token):
                result.extend(token[index : index + 2] for index in range(len(token) - 1))
    return tuple(result)


@dataclass(frozen = True)
class Segment:
    """一条完整或切开的原消息在规范化文本中的区间。"""

    message_id: str
    seq: int
    time: datetime
    text: str
    start: int
    end: int
    whole: bool


def split_message(
    *, message_id: str, seq: int, time: datetime, text: str, limit: int
) -> list[Segment]:
    size = units(text)
    if size <= limit:
        return [
            Segment(
                message_id = message_id,
                seq = seq,
                time = time,
                text = text,
                start = 0,
                end = len(text),
                whole = True,
            )
        ]
    parts = []
    start = count = 0
    for index, char in enumerate(text):
        count += 1 if char.isascii() else 4
        if count > limit:
            parts.append(
                Segment(
                    message_id = message_id,
                    seq = seq,
                    time = time,
                    text = text[start:index],
                    start = start,
                    end = index,
                    whole = False,
                )
            )
            start, count = index, 1 if char.isascii() else 4
    parts.append(
        Segment(
            message_id = message_id,
            seq = seq,
            time = time,
            text = text[start:],
            start = start,
            end = len(text),
            whole = False,
        )
    )
    return parts


def group_segments(
    *, parts: list[Segment], budget: int, overlap: int, gap: int, boundaries: tuple[int, ...] = ()
) -> list[list[Segment]]:
    """切分按时间和长度推进，重叠只带完整消息。"""
    chunks = []
    current = []
    size = 0
    for part in parts:
        part_size = units(part.text) + 1
        separated = current and (
            (part.time - current[-1].time).total_seconds() >= gap
            or bisect_left(boundaries, part.seq) != bisect_left(boundaries, current[-1].seq)
        )
        if current and (separated or not part.whole or size + part_size > budget):
            chunks.append(current)
            current = current[-overlap:] if overlap and not separated and part.whole else []
            while current and (
                not all(item.whole for item in current)
                or sum(units(item.text) + 1 for item in current) + part_size > budget
            ):
                current = current[1:]
            size = sum(units(item.text) + 1 for item in current)
        current.append(part)
        size += part_size
        if not part.whole:
            chunks.append(current)
            current = []
            size = 0
    if current:
        chunks.append(current)
    return chunks
