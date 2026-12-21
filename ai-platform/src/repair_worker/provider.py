import json
import logging
import os
import re
from contextvars import ContextVar
from dataclasses import dataclass
from typing import Literal, Protocol

import httpx
from openai import (APIConnectionError, APIError, APIResponseValidationError, APIStatusError,
                    APITimeoutError, AsyncOpenAI)
from pydantic import BaseModel


APPROVED_MODELS = frozenset(("gpt-6.2-sol", "gpt-5.4-mini"))
_response_status: ContextVar[int | None] = ContextVar("provider_response_status", default=None)


async def _capture_response_status(response: httpx.Response):
    _response_status.set(response.status_code)


@dataclass(frozen=True)
class Reply:
    outcome: str
    text: str = ""
    request_id: str | None = None
    input_tokens: int | None = None
    output_tokens: int | None = None
    retry_after: int | None = None
    cached_input_tokens: int | None = None
    service_tier: str | None = None
    diagnostic: str | None = None
    cache_write_input_tokens: int | None = None
    reasoning_tokens: int | None = None
    provider_status: int | None = None


class SchemaContractError(ValueError):
    """A local response model cannot be represented by the strict API schema contract."""


def strict_json_schema(model: type[BaseModel]) -> dict:
    schema = model.model_json_schema()

    def normalize(node):
        if isinstance(node, list):
            return [normalize(value) for value in node]
        if not isinstance(node, dict):
            return node
        node.pop("default", None)
        properties = node.get("properties")
        if isinstance(properties, dict):
            node["required"] = list(properties)
            node["additionalProperties"] = False
        for value in node.values():
            normalize(value)
        return node

    normalized = normalize(schema)
    validate_strict_schema(normalized)
    return normalized


def validate_strict_schema(schema: dict) -> None:
    if not isinstance(schema, dict) or schema.get("type") != "object":
        raise SchemaContractError("Root schema must be an object")

    def visit(node):
        if isinstance(node, list):
            for value in node:
                visit(value)
            return
        if not isinstance(node, dict):
            return
        properties = node.get("properties")
        if properties is not None:
            if not isinstance(properties, dict) or node.get("additionalProperties") is not False:
                raise SchemaContractError("Object must forbid additional properties")
            if set(node.get("required", ())) != set(properties):
                raise SchemaContractError("Every object property must be required")
        for value in node.values():
            visit(value)

    visit(schema)


class Provider(Protocol):
    async def complete(self, model: str, system: str, data: str, schema: type[BaseModel], output_cap: int) -> Reply: ...


def responses_payload(model, system, data, schema, output_cap, reasoning_effort=None):
    request = dict(model=model, instructions=system, input=data, max_output_tokens=output_cap,
                   store=False, service_tier="default", tools=[],
                   text={"format": {"type": "json_schema", "name": schema.__name__.lower() + "_v1",
                                    "strict": True, "schema": strict_json_schema(schema)}})
    if reasoning_effort is not None:
        request["reasoning"] = {"effort": reasoning_effort}
    return request


class OpenAIProvider:
    def __init__(self, *, reasoning_effort: Literal["low"] | None = None):
        if reasoning_effort not in (None, "low"):
            raise ValueError("Unsupported reasoning effort")
        self.reasoning_effort = reasoning_effort
        for namespace in ("httpx", "httpcore", "openai"):
            logger = logging.getLogger(namespace)
            logger.setLevel(logging.CRITICAL + 1)
            logger.handlers.clear()
            logger.propagate = False
        key = os.environ.get("OPENAI_API_KEY")
        if not key or not key.isascii() or not key.isprintable() or any(c.isspace() for c in key):
            raise ValueError("OPENAI_API_KEY is unavailable or invalid")
        self.client = AsyncOpenAI(api_key=key, base_url="https://api.openai.com/v1",
                                  max_retries=0, timeout=45,
                                  http_client=httpx.AsyncClient(trust_env=False, follow_redirects=False,
                                                               timeout=httpx.Timeout(45, connect=4),
                                                               event_hooks={"response": [_capture_response_status]}))

    async def complete(self, model, system, data, schema, output_cap):
        if model not in APPROVED_MODELS:
            return Reply("PROVIDER_FAILED", diagnostic="PROVIDER_MODEL")
        request = responses_payload(model, system, data, schema, output_cap, self.reasoning_effort)
        _response_status.set(None)
        try:
            response = await self.client.responses.create(**request)
        except APITimeoutError:
            return Reply("RETRYABLE", diagnostic="PROVIDER_TIMEOUT", provider_status=_response_status.get())
        except APIStatusError as error:
            status = error.status_code if 100 <= error.status_code <= 599 else None
            if error.status_code == 408:
                return Reply("RETRYABLE", diagnostic="PROVIDER_TIMEOUT", provider_status=status)
            if error.status_code == 429:
                header = error.response.headers.get("retry-after", "")
                delay = min(30, int(header)) if header.isascii() and header.isdecimal() and len(header) <= 4 else None
                return Reply("RETRYABLE", retry_after=delay, diagnostic="PROVIDER_RATE_LIMIT", provider_status=status)
            if error.status_code >= 500:
                return Reply("RETRYABLE", diagnostic="PROVIDER_UNAVAILABLE", provider_status=status)
            category = {401: "PROVIDER_AUTHENTICATION", 403: "PROVIDER_PERMISSION"}.get(
                error.status_code, "PROVIDER_INVALID_REQUEST")
            return Reply("PROVIDER_FAILED", diagnostic=category, provider_status=status)
        except APIResponseValidationError as error:
            response = getattr(error, "response", None)
            status = getattr(response, "status_code", None)
            return Reply("PROVIDER_FAILED", diagnostic="PROVIDER_RESPONSE_PARSE",
                         provider_status=status if type(status) is int and 100 <= status <= 599 else None)
        except (json.JSONDecodeError, UnicodeDecodeError):
            return Reply("PROVIDER_FAILED", diagnostic="PROVIDER_RESPONSE_PARSE", provider_status=_response_status.get())
        except APIConnectionError:
            return Reply("RETRYABLE", diagnostic="PROVIDER_UNAVAILABLE", provider_status=_response_status.get())
        except APIError:
            return Reply("PROVIDER_FAILED", diagnostic="PROVIDER_PROTOCOL", provider_status=_response_status.get())

        usage = response.usage
        details = getattr(usage, "input_tokens_details", None)
        output_details = getattr(usage, "output_tokens_details", None)
        request_id = response._request_id
        audit = dict(request_id=request_id if isinstance(request_id, str)
                     and re.fullmatch(r"req_[A-Za-z0-9]{1,96}", request_id) else None,
                     provider_status=_response_status.get(),
                     input_tokens=usage.input_tokens if usage else None,
                     output_tokens=usage.output_tokens if usage else None,
                     cached_input_tokens=details.cached_tokens if details else None,
                     cache_write_input_tokens=getattr(details, "cache_write_tokens", None),
                     reasoning_tokens=getattr(output_details, "reasoning_tokens", None),
                     service_tier=getattr(response, "service_tier", None))
        messages = [item for item in response.output if item.type == "message"
                    and getattr(item, "phase", None) != "commentary"]
        if any(part.type == "refusal" for item in messages for part in item.content):
            return Reply("REFUSAL", diagnostic="PROVIDER_REFUSAL", **audit)
        if response.status == "incomplete":
            reason = getattr(response.incomplete_details, "reason", None)
            diagnostic = {"max_output_tokens": "OUTPUT_TOKEN_LIMIT",
                          "content_filter": "OUTPUT_CONTENT_FILTER"}.get(reason, "OUTPUT_INCOMPLETE")
            return Reply("INVALID_OUTPUT", diagnostic=diagnostic, **audit)
        if response.status != "completed":
            return Reply("PROVIDER_FAILED", diagnostic="PROVIDER_RESPONSE_STATE", **audit)
        if usage is None:
            return Reply("INVALID_OUTPUT", diagnostic="OUTPUT_USAGE_MISSING", **audit)
        finals = [item for item in messages if getattr(item, "phase", None) == "final_answer"]
        selected = finals or messages
        if not selected:
            return Reply("INVALID_OUTPUT", diagnostic="OUTPUT_NO_FINAL", **audit)
        if len(selected) != 1:
            return Reply("INVALID_OUTPUT", diagnostic="OUTPUT_AMBIGUOUS_FINAL", **audit)
        if getattr(selected[0], "status", None) not in (None, "completed"):
            return Reply("INVALID_OUTPUT", diagnostic="OUTPUT_INCOMPLETE", **audit)
        output = "".join(part.text for part in selected[0].content if part.type == "output_text" and part.text)
        if not output.strip():
            return Reply("INVALID_OUTPUT", diagnostic="OUTPUT_NO_FINAL", **audit)
        return Reply("SUCCESS", output, **audit)

    async def close(self):
        await self.client.close()


def input_cap(system, data, schema):
    schema_bytes = json.dumps(strict_json_schema(schema), ensure_ascii=True, separators=(",", ":")).encode()
    # Byte counting bounds tokenization for these ASCII prompts. Reserve framing overhead as well.
    return len(system.encode("ascii")) + len(data.encode("ascii")) + len(schema_bytes) + 1024
