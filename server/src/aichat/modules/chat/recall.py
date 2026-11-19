"""单轮共享的检索预算、近期去重和记忆工具。"""

import asyncio
import json
from dataclasses import replace

from pydantic import BaseModel, Field, ValidationError

from aichat.modules.accounts import AccountError
from aichat.modules.memory.search import Memory, MemoryScope, SearchRequest
from aichat.modules.memory.text import units


class NearbyQuery(BaseModel):
    """读取指定原消息的前后记录。"""

    message_id: str = Field(max_length = 64)
    before: int = Field(default = 4, ge = 0, le = 20)
    after: int = Field(default = 4, ge = 0, le = 20)
    conversation_id: str | None = Field(default = None, max_length = 64)


class NameQuery(BaseModel):
    """用当前或曾用昵称寻找对应身份。"""

    name: str = Field(min_length = 1, max_length = 64)
    conversation_id: str | None = Field(default = None, max_length = 64)


class SourceQuery(BaseModel):
    """列出当前角色的私聊、群聊和朋友圈来源。"""


def _function(name: str, description: str, schema: type[BaseModel]) -> dict:
    return {
        'type': 'function',
        'function': {
            'name': name,
            'description': description,
            'parameters': schema.model_json_schema(),
        },
    }


MEMORY_TOOLS = [
    _function(
        'search_memory',
        '检索角色可见的聊天或朋友圈原文，可按来源、作者、提及、引用及时间筛选。留空 query 按时间查询。',
        SearchRequest,
    ),
    _function('expand_memory', '按原消息 ID 展开附近记录，适合确认问答和话题背景。', NearbyQuery),
    _function('resolve_memory_name', '按昵称或曾用名查找会话参与者的稳定 ID。', NameQuery),
    _function('list_memory_sources', '列出当前角色可检索的私聊、群聊及朋友圈来源 ID。', SourceQuery),
]


class Recall:
    """自动与按需查询共用一轮预算和已提供的原文。"""

    def __init__(self, *, memory: Memory, scope: MemoryScope, budget: int, task_id: str):
        self.memory = memory
        self.scope = scope
        self.task_id = task_id
        self.budget = budget * 4
        self.recent: set[str] = set()
        self.records: dict[str, dict] = {}

    def update_recent(self, *, context: dict) -> None:
        self.recent = {item['id'] for item in context['messages']}
        for message_id in self.recent:
            self.records.pop(message_id, None)

    def evidence(self) -> str:
        return json.dumps(
            obj = list(self.records.values()), ensure_ascii = False, separators = (',', ':')
        )

    def _include(self, *, records: list[dict], ceiling: int) -> list[dict]:
        used = units(self.evidence())
        added = []
        for raw in sorted(records, key = lambda value: not value.get('match', True)):
            message_id = raw['id']
            if message_id in self.recent or message_id in self.records:
                continue
            entry = {
                'id': message_id,
                'sender_id': raw['sender_id'],
                'sender_name': raw['sender_name'],
                'time': raw['created_at'],
                'source': raw['source_title'],
                'conversation_id': raw['conversation_id'],
                'kind': '命中原文' if raw.get('match', True) else '邻近背景',
                'text': raw.get('excerpt', raw['text']),
            }
            if raw['reference_id']:
                entry['reference_id'] = raw['reference_id']
            if raw.get('post_id'):
                entry['post_id'] = raw['post_id']
                entry['record_type'] = raw['kind']
            if raw['mentioned_ids']:
                entry['mentioned_ids'] = raw['mentioned_ids']
            if raw['sender_revoked']:
                entry['sender_revoked'] = True
            remaining = ceiling - used - 1
            encoded = units(json.dumps(obj = entry, ensure_ascii = False, separators = (',', ':')))
            if encoded > remaining:
                # 长原文只带当前可容纳的摘录，完整内容仍可定位。
                remaining_text = remaining - encoded + units(entry['text'])
                if remaining_text < 64:
                    continue
                entry['text'] = entry['text'][: remaining_text // 4 - 1] + '…'
                encoded = units(json.dumps(obj = entry, ensure_ascii = False, separators = (',', ':')))
                if encoded > remaining:
                    continue
            self.records[message_id] = entry
            added.append(entry)
            used += encoded + 1
        return added

    def _include_results(self, *, result: dict, ceiling: int) -> list[dict]:
        """片段按时间展示，注入模型时先为各片段的命中位置预留预算。"""
        hits = result.get('hits', [])
        anchors = {hit['anchor_id'] for hit in hits}
        records = [
            *result.get('records', []),
            *(record for hit in hits for record in hit['records']),
        ]
        records.sort(key = lambda record: record['id'] not in anchors)
        return self._include(records = records, ceiling = ceiling)

    async def automatic(self, *, context: dict) -> None:
        """近期输入已在回复上下文，只回补更早的相关记录。"""
        self.update_recent(context = context)
        if self.budget == 0:
            return
        inputs = set(context['input_ids'])
        query = '\n'.join(item['text'] for item in context['messages'] if item['id'] in inputs)
        if query.strip():
            try:
                result = await self.memory.search(
                    task_id = self.task_id,
                    scope = self.scope,
                    request = SearchRequest(query = query[-1500:], limit = 4),
                    excluded = self.recent | self.records.keys(),
                )
            except AccountError:
                return
            self._include_results(result = result, ceiling = self.budget * 3 // 4)

    async def call(self, *, name: str, arguments: str) -> dict:
        try:
            if name == 'list_memory_sources':
                result = await asyncio.to_thread(self.memory.sources, scope = self.scope)
                return {'sources': result}
            if name == 'resolve_memory_name':
                request = NameQuery.model_validate_json(json_data = arguments)
                identities = await asyncio.to_thread(
                    self.memory.resolve_name,
                    scope = replace(
                        self.scope,
                        conversation_id = request.conversation_id or self.scope.conversation_id,
                    ),
                    name = request.name,
                )
                return {'identities': identities}
            if name == 'expand_memory':
                request = NearbyQuery.model_validate_json(json_data = arguments)
                result = await asyncio.to_thread(
                    self.memory.expand,
                    scope = replace(
                        self.scope,
                        conversation_id = request.conversation_id or self.scope.conversation_id,
                    ),
                    **request.model_dump(exclude = {'conversation_id'}),
                )
                for item in result['records']:
                    item['match'] = item['id'] == result['anchor_id']
                return {
                    'anchor_id': result['anchor_id'],
                    'records': self._include(
                        records = result['records'],
                        ceiling = self.budget,
                    ),
                }
            request = SearchRequest.model_validate_json(json_data = arguments)
            result = await self.memory.search(
                task_id = self.task_id,
                scope = self.scope,
                request = request,
                excluded = self.recent | self.records.keys(),
            )
            return {
                'records': self._include_results(result = result, ceiling = self.budget),
                'next_before': result.get('next_before'),
            }
        except ValidationError:
            return {'error': '查询条件无效'}
        except AccountError as error:
            return {'error': error.message}
