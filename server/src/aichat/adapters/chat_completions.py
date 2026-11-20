"""Chat Completions 协议与供应商用量记录。"""

from datetime import UTC, datetime
from decimal import Decimal
from uuid import uuid4

import httpx

from aichat.adapters.credentials import CredentialFailure, Credentials, check_response
from aichat.config import ModelService
from aichat.adapters.request_scope import check_reply_scope
from aichat.storage.database import Database
from aichat.storage.media import MediaCall
from aichat.storage.tables import ModelCall


class ModelFailure(Exception):
    """模型请求或返回内容未能完成当前回合。"""


def preparation_tools(
    *,
    model: ModelService,
    local_tools: list[dict],
    search: bool,
    read_url: bool,
) -> list[dict]:
    """按供应商协议声明准备阶段可用的工具。"""
    if model.protocol != 'deepseek':
        return local_tools
    native_tools = []
    if search:
        native_tools.append({'type': 'deepseek_web_search'})
    if read_url:
        native_tools.append({'type': 'deepseek_read_url'})
    if native_tools:
        return native_tools
    return local_tools


def estimate_cost(*, model: ModelService, usage: dict) -> Decimal:
    """使用计费次数，不把搜索结果块数当作搜索费用。"""
    cached = usage.get('prompt_cache_hit_tokens')
    if cached is None:
        cached = (usage.get('prompt_tokens_details') or {}).get('cached_tokens') or 0
    missed = usage.get('prompt_cache_miss_tokens')
    if missed is None:
        missed = (usage.get('prompt_tokens') or 0) - cached
    tools = usage.get('server_tool_use') or {}
    return (
        Decimal(missed) * model.price.input_per_million / 1000000
        + Decimal(cached) * model.price.cached_input_per_million / 1000000
        + Decimal(usage.get('completion_tokens') or 0) * model.price.output_per_million / 1000000
        + Decimal((tools.get('tool_search') or 0) + (tools.get('tool_image_search') or 0))
        * model.price.search_per_request
        + Decimal(tools.get('tool_fetch') or 0) * model.price.fetch_per_request
    )


class CompletionGateway:
    """完整保存原始消息与用量，密钥仅用于 HTTP 请求头。"""

    def __init__(self, *, database: Database, client: httpx.AsyncClient, credentials: Credentials) -> None:
        self.database = database
        self.client = client
        self.credentials = credentials

    async def complete(
        self,
        *,
        task_id: str | None,
        account_id: str,
        model: ModelService,
        stage: str,
        messages: list[dict],
        tools: list[dict] | None = None,
        json_mode: bool = False,
        asset_id: str | None = None,
    ) -> dict:
        key = self.credentials.bind(account_id = account_id, group = model.api_key_env)
        request = {
            'model': model.model,
            'messages': messages,
            'max_tokens': model.max_tokens,
            'temperature': model.temperature,
        }
        if model.protocol == 'deepseek':
            request['thinking'] = {'type': 'enabled' if model.thinking else 'disabled'}
        if tools:
            request['tools'] = tools
        if json_mode:
            request['response_format'] = {'type': 'json_object'}
        call_id = str(uuid4())
        created = datetime.now(tz = UTC).isoformat()
        if task_id is None:
            record = MediaCall(
                id = call_id, account_id = account_id, asset_id = asset_id,
                operation = stage, service_id = model.id,
                price = model.price.model_dump(mode = 'json') | {'credential': key.attribution()},
                status = 'calling', created_at = created,
            )
        else:
            # 请求审计保存消息结构，原图字节由附件目录承担。
            recorded_messages = [
                message | {'content': [
                    {'type': 'image_url', 'image_url': {'url': '[附件图像]'}}
                    if block.get('type') == 'image_url' else block
                    for block in message['content']
                ]} if isinstance(message.get('content'), list) else message
                for message in messages
            ]
            record = ModelCall(
                id = call_id, account_id = account_id, task_id = task_id,
                stage = stage, model_id = model.id,
                model_snapshot = model.model_dump(mode = 'json') | {'credential': key.attribution()},
                request = request | {'messages': recorded_messages}, status = 'calling', created_at = created,
            )
        with self.database.session(write = True) as session:
            check_reply_scope(session = session)
            session.add(instance = record)
        try:
            response = await self.client.post(
                url = model.base_url.rstrip('/') + '/chat/completions',
                headers = key.headers(),
                json = request,
            )
            await check_response(response = response)
            payload = response.json()
        except (httpx.HTTPError, ValueError, CredentialFailure) as error:
            with self.database.session(write = True) as session:
                call = session.get(entity = type(record), ident = call_id)
                call.status = 'uncertain' if isinstance(error, httpx.TransportError) else 'failed'
                call.error = error.reason if isinstance(error, CredentialFailure) else type(error).__name__
            if isinstance(error, CredentialFailure):
                raise
            raise ModelFailure('模型服务暂未完成请求') from error
        usage = payload.get('usage')
        with self.database.session(write = True) as session:
            call = session.get(entity = type(record), ident = call_id)
            if isinstance(call, ModelCall):
                call.response = payload
            call.usage = usage
            call.status = 'completed'
            call.estimated_cost = str(estimate_cost(model = model, usage = usage)) if usage else None
        choices = payload.get('choices', [])
        if not choices or choices[0].get('finish_reason') in ('length', 'content_filter'):
            raise ModelFailure('模型未返回完整内容')
        return choices[0]['message']
