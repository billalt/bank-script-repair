import json
import logging
import os
from dataclasses import dataclass
from typing import Protocol

import httpx
from openai import APIConnectionError, APIError, APIStatusError, AsyncOpenAI
from pydantic import BaseModel


APPROVED_MODELS = frozenset(("gpt-6.2-sol", "gpt-5.4-mini"))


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


class Provider(Protocol):
    async def complete(self, model: str, system: str, data: str, schema: type[BaseModel], output_cap: int) -> Reply: ...


class OpenAIProvider:
    def __init__(self):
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
                                                               timeout=httpx.Timeout(45, connect=4)))

    async def complete(self, model, system, data, schema, output_cap):
        if model not in APPROVED_MODELS:
            return Reply("PROVIDER_FAILED")
        try:
            response = await self.client.responses.create(
                model=model, instructions=system, input=data, max_output_tokens=output_cap,
                store=False, service_tier="default", tools=[],
                text={"format": {"type": "json_schema", "name": schema.__name__.lower() + "_v1",
                                 "strict": True, "schema": schema.model_json_schema()}},
            )
        except APIConnectionError:
            return Reply("RETRYABLE")
        except APIStatusError as error:
            if error.status_code in (408, 429) or error.status_code >= 500:
                header = error.response.headers.get("retry-after", "")
                delay = min(30, int(header)) if header.isascii() and header.isdecimal() and len(header) <= 4 else None
                return Reply("RETRYABLE", retry_after=delay)
            return Reply("PROVIDER_FAILED")
        except APIError:
            return Reply("PROVIDER_FAILED")

        usage = response.usage
        details = getattr(usage, "input_tokens_details", None)
        audit = dict(request_id=response._request_id,
                     input_tokens=usage.input_tokens if usage else None,
                     output_tokens=usage.output_tokens if usage else None,
                     cached_input_tokens=details.cached_tokens if details else None,
                     service_tier=getattr(response, "service_tier", None))
        if any(getattr(part, "type", None) == "refusal" for item in response.output
               for part in getattr(item, "content", ())):
            return Reply("REFUSAL", **audit)
        if response.status != "completed" or usage is None:
            return Reply("INVALID_OUTPUT", **audit)
        return Reply("SUCCESS", response.output_text, **audit)

    async def close(self):
        await self.client.close()


def input_cap(system, data, schema):
    schema_bytes = json.dumps(schema.model_json_schema(), ensure_ascii=True, separators=(",", ":")).encode()
    # Byte counting bounds tokenization for these ASCII prompts. Reserve framing overhead as well.
    return len(system.encode("ascii")) + len(data.encode("ascii")) + len(schema_bytes) + 1024
