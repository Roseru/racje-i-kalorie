"""One bounded OpenAI request for a photo proposal or an energy explanation."""

import base64
import json
import re

import httpx
from pydantic import ValidationError

from calorie_app.integrations.provider.energy import (
    SYSTEM_PROMPT,
    parse_explanation,
    validate_aggregates,
)
from calorie_app.integrations.provider.protocol import ProviderOutcome
from calorie_app.modules.ai.configuration import (
    OPENAI_MODEL,
    OPENAI_PHOTO_MODELS,
    OPENAI_REST_PROFILE_VERSION,
)
from calorie_app.modules.ai.image_preparation import MAX_IMAGE_BYTES
from calorie_app.modules.ai.prompts import (
    INPUT_TOKEN_LIMIT,
    OUTPUT_TOKEN_LIMIT,
    provider_schema,
    system_prompt,
)
from calorie_app.modules.ai.result import ProviderResultError, parse_bounded_json, parse_food_result
from calorie_app.modules.energy.schemas import Explanation

ENDPOINT = "https://api.openai.com/v1/chat/completions"
MAX_RESPONSE_BYTES = 64 * 1024
REQUEST_TIMEOUT_SECONDS = 30


def build_request(image: bytes, model: str = OPENAI_MODEL) -> dict:
    image_url = "data:image/jpeg;base64," + base64.b64encode(image).decode("ascii")
    return _request(
        "food_photo",
        system_prompt(),
        [
            {"type": "image_url", "image_url": {"url": image_url, "detail": "high"}},
        ],
        provider_schema(),
        model,
    )


def build_energy_request(aggregates: dict) -> dict:
    return _request(
        "energy_explanation",
        SYSTEM_PROMPT,
        json.dumps(validate_aggregates(aggregates), allow_nan=False),
        Explanation.model_json_schema(),
        OPENAI_MODEL,
    )


def _request(name: str, prompt: str, content: str | list, schema: dict, model: str) -> dict:
    return {
        "model": model,
        "store": False,
        "service_tier": "default",
        "max_completion_tokens": OUTPUT_TOKEN_LIMIT,
        "reasoning_effort": "none",
        "messages": [
            {"role": "developer", "content": prompt},
            {"role": "user", "content": content},
        ],
        "response_format": {
            "type": "json_schema",
            "json_schema": {
                "name": name,
                "strict": True,
                "schema": schema,
            },
        },
    }


def parse_response(
    raw: bytes, *, purpose: str = "food_photo", model: str = OPENAI_MODEL
) -> ProviderOutcome:
    try:
        value = parse_bounded_json(raw, max_bytes=MAX_RESPONSE_BYTES)
        if value.get("model") != model or value.get("object") != "chat.completion":
            raise ProviderResultError("provider_result_invalid")
        choices = value.get("choices")
        if choices == []:
            raise ProviderResultError("provider_no_candidates")
        if not isinstance(choices, list) or len(choices) != 1 or not isinstance(choices[0], dict):
            raise ProviderResultError("provider_result_invalid")
        choice = choices[0]
        message = choice.get("message")
        if not isinstance(message, dict) or message.get("role") != "assistant":
            raise ProviderResultError("provider_parts_invalid")
        reason = choice.get("finish_reason")
        if reason == "content_filter" or isinstance(message.get("refusal"), str):
            raise ProviderResultError("provider_safety_block")
        if reason == "length":
            raise ProviderResultError("provider_result_truncated")
        if reason != "stop" or not isinstance(message.get("content"), str):
            raise ProviderResultError("provider_parts_invalid")
        if any(message.get(key) is not None for key in ("refusal", "tool_calls", "function_call")):
            raise ProviderResultError("provider_parts_invalid")
        usage = value.get("usage")
        if not isinstance(usage, dict):
            raise ProviderResultError("provider_usage_invalid")
        counts = [usage.get(key) for key in ("prompt_tokens", "completion_tokens", "total_tokens")]
        if any(type(count) is not int or count < 0 for count in counts):
            raise ProviderResultError("provider_usage_invalid")
        input_tokens, output_tokens, total_tokens = counts
        if input_tokens > INPUT_TOKEN_LIMIT:
            raise ProviderResultError("provider_input_too_large")
        if output_tokens > OUTPUT_TOKEN_LIMIT or total_tokens != input_tokens + output_tokens:
            raise ProviderResultError("provider_usage_invalid")
        raw_result = message["content"].encode("utf-8")
        if purpose == "energy_adjustment":
            result = parse_explanation(raw_result)
        else:
            result = parse_food_result(raw_result)
        return ProviderOutcome(
            "ok",
            result=result,
            input_tokens=input_tokens,
            output_tokens=output_tokens,
            thoughts_tokens=0,
            total_tokens=total_tokens,
            model_version=model,
        )
    except ProviderResultError as error:
        return ProviderOutcome(error.code)
    except (UnicodeError, ValidationError):
        return ProviderOutcome("provider_result_invalid")


def rest_call(
    call_kind: str, payload: bytes | dict, config: dict, timeout_seconds: float
) -> ProviderOutcome:
    key = config.get("api_key")
    purpose = config.get("purpose", "food_photo")
    model = config.get("model")
    if (
        config.get("environment") not in {"development", "production"}
        or config.get("live_authorized") is not True
        or not isinstance(model, str)
        or model not in (OPENAI_PHOTO_MODELS if purpose == "food_photo" else {OPENAI_MODEL})
        or config.get("rest_profile_version") != OPENAI_REST_PROFILE_VERSION
        or not isinstance(key, str)
        or re.fullmatch(r"[!-~]{1,4096}", key) is None
        or call_kind not in {"countTokens", "generateContent"}
    ):
        return ProviderOutcome("provider_unavailable", sent=False)
    try:
        if purpose == "energy_adjustment" and isinstance(payload, dict):
            request = build_energy_request(payload)
            image_tokens = 0
        elif (
            purpose == "food_photo"
            and isinstance(payload, bytes)
            and len(payload) <= MAX_IMAGE_BYTES
            and payload.startswith(b"\xff\xd8")
        ):
            request = build_request(b"", model)
            # High detail allows up to 2,500 image patches at 1.2 tokens per patch.
            image_tokens = 3000
        else:
            return ProviderOutcome("provider_unavailable", sent=False)
    except (ValueError, TypeError):
        return ProviderOutcome("provider_unavailable", sent=False)
    # Bound fixed text and aggregate data conservatively by UTF-8 bytes plus framing.
    fixed_json = json.dumps(request, ensure_ascii=False, separators=(",", ":"))
    fixed_bytes = len(fixed_json.encode("utf-8"))
    if image_tokens + fixed_bytes + 256 > INPUT_TOKEN_LIMIT:
        return ProviderOutcome("provider_input_too_large", sent=False)
    if call_kind == "countTokens":
        return ProviderOutcome("ok", token_count=INPUT_TOKEN_LIMIT, sent=False)
    if purpose == "food_photo":
        request = build_request(payload, model)
    try:
        with (
            httpx.Client(
                timeout=min(timeout_seconds, REQUEST_TIMEOUT_SECONDS),
                trust_env=False,
                follow_redirects=False,
                transport=httpx.HTTPTransport(verify=True, trust_env=False, retries=0),
            ) as client,
            client.stream(
                "POST",
                ENDPOINT,
                json=request,
                headers={"Authorization": f"Bearer {key}", "Accept-Encoding": "identity"},
            ) as response,
        ):
            status = response.status_code
            if status == 429:
                return ProviderOutcome(
                    "ai_quota_exhausted", retry_kind="unknown", http_status=status
                )
            if status >= 500 or status == 408:
                return ProviderOutcome("provider_result_unknown", http_status=status)
            if status != 200:
                return ProviderOutcome("provider_unavailable", http_status=status)
            if response.headers.get("content-encoding", "identity") != "identity":
                return ProviderOutcome("provider_response_size")
            content_type = response.headers.get("content-type", "").split(";", 1)[0].strip()
            if content_type != "application/json":
                return ProviderOutcome("provider_json_invalid")
            raw = bytearray()
            for chunk in response.iter_raw(chunk_size=8192):
                if len(raw) + len(chunk) > MAX_RESPONSE_BYTES:
                    return ProviderOutcome("provider_response_size")
                raw.extend(chunk)
            return parse_response(bytes(raw), purpose=purpose, model=model)
    except (httpx.ConnectError, httpx.ConnectTimeout):
        return ProviderOutcome("provider_unavailable", sent=False)
    except (httpx.HTTPError, OSError):
        return ProviderOutcome("provider_result_unknown")
