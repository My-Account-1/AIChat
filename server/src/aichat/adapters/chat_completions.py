"""Chat Completions 协议与供应商用量记录。"""

import asyncio
import logging
from datetime import UTC, datetime
from decimal import Decimal
from uuid import uuid4

import httpx
from sqlalchemy import update

from aichat.adapters.credentials import CredentialFailure, Credentials, check_response
from aichat.config import ModelService
from aichat.adapters.request_scope import admit_call
from aichat.storage.database import Database
from aichat.storage.media import MediaCall
from aichat.storage.tables import ModelCall

logger = logging.getLogger(__name__)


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


def _counter(value: object) -> int:
    if type(value) is not int or value < 0:
        raise ValueError('供应商计数必须为非负整数')
    return value


def _optional_counter(value: object) -> int:
    return 0 if value is None else _counter(value)


def estimate_cost(*, model: ModelService, usage: dict) -> Decimal:
    """使用计费次数，不把搜索结果块数当作搜索费用。"""
    details = usage.get('prompt_tokens_details')
    if details is None:
        details = {}
    hit = usage.get('prompt_cache_hit_tokens')
    nested_cached = details.get('cached_tokens')
    cached = _optional_counter(hit if hit is not None else nested_cached)
    miss = usage.get('prompt_cache_miss_tokens')
    if miss is not None:
        if hit is None and nested_cached is None and 'prompt_tokens' not in usage:
            raise ValueError('供应商未返回完整输入用量')
        missed = _counter(miss)
        if 'prompt_tokens' in usage and _counter(usage['prompt_tokens']) != missed + cached:
            raise ValueError('供应商输入用量不一致')
    else:
        missed = _counter(_counter(usage['prompt_tokens']) - cached)
    output = _counter(usage['completion_tokens'])
    if 'total_tokens' in usage:
        _counter(usage['total_tokens'])
    tools = usage.get('server_tool_use')
    if tools is None:
        tools = {}
    return (
        Decimal(missed) * model.price.input_per_million / 1000000
        + Decimal(cached) * model.price.cached_input_per_million / 1000000
        + Decimal(output) * model.price.output_per_million / 1000000
        + Decimal(
            _optional_counter(tools.get('tool_search'))
            + _optional_counter(tools.get('tool_image_search'))
        )
        * model.price.search_per_request
        + Decimal(_optional_counter(tools.get('tool_fetch'))) * model.price.fetch_per_request
    )


def _cost(model: ModelService, usage: object) -> str | None:
    """用量缺失或格式异常时保留未知估价。"""
    if not isinstance(usage, dict) or not usage:
        return None
    try:
        cost = estimate_cost(model = model, usage = usage)
    except (TypeError, ValueError, KeyError, AttributeError, ArithmeticError):
        return None
    return str(cost) if cost.is_finite() and cost >= 0 else None


def _message(payload: dict) -> dict:
    """在适配器内核对 Chat Completions 的成功响应。"""
    choices = payload.get('choices')
    if not isinstance(choices, list) or not choices or not isinstance(choices[0], dict):
        raise ModelFailure('模型未返回完整内容')
    choice = choices[0]
    message = choice.get('message')
    if not isinstance(message, dict) or choice.get('finish_reason') in ('length', 'content_filter'):
        raise ModelFailure('模型未返回完整内容')
    calls = message.get('tool_calls')
    content = message.get('content')
    if calls is not None and not isinstance(calls, list):
        raise ModelFailure('模型返回的工具调用格式无效')
    if (content is not None and not isinstance(content, str)) or (content is None and not calls):
        raise ModelFailure('模型未返回完整内容')
    if calls and any(
        not isinstance(call, dict) or not isinstance(call.get('id'), str)
        or not isinstance(call.get('function'), dict)
        or not isinstance(call['function'].get('name'), str)
        or not isinstance(call['function'].get('arguments'), str)
        for call in calls
    ):
        raise ModelFailure('模型返回的工具调用格式无效')
    return message | {'tool_calls': calls or []}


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
            admit_call(session = session, record = record)
        try:
            response = await self.client.post(
                url = model.base_url.rstrip('/') + '/chat/completions',
                headers = key.headers(),
                json = request,
            )
            await check_response(response = response)
            payload = response.json()
            if not isinstance(payload, dict):
                raise ValueError('模型响应需要 JSON 对象')
        except asyncio.CancelledError:
            table = type(record)
            try:
                with self.database.session(write = True) as session:
                    session.execute(
                        statement = update(table)
                        .where(table.id == call_id, table.status == 'calling')
                        .values(status = 'uncertain'),
                    )
            except Exception:
                logger.exception('取消模型调用后未能更新调用账本 %s', call_id)
            raise
        except (httpx.HTTPError, ValueError, CredentialFailure) as error:
            with self.database.session(write = True) as session:
                call = session.get(entity = type(record), ident = call_id)
                call.status = 'uncertain' if isinstance(error, httpx.TransportError) else 'failed'
                call.error = error.reason if isinstance(error, CredentialFailure) else type(error).__name__
            if isinstance(error, CredentialFailure):
                raise
            raise ModelFailure('模型服务暂未完成请求') from error
        error = None
        try:
            message = _message(payload)
        except ModelFailure as failure:
            error = failure
        raw_usage = payload.get('usage')
        usage = raw_usage if isinstance(raw_usage, dict) else None
        cost = _cost(model, usage)
        with self.database.session(write = True) as session:
            call = session.get(entity = type(record), ident = call_id)
            if isinstance(call, ModelCall):
                call.response = payload
            call.usage = usage
            call.status = 'failed' if error else 'completed'
            call.error = 'invalid_response' if error else None
            call.estimated_cost = cost
        if error:
            raise error
        return message
