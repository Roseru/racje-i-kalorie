import json

import httpx
import pytest
from pydantic import SecretStr

from calorie_app.core.config import Settings
from calorie_app.integrations import openai
from calorie_app.integrations.provider.mock import sample_food
from calorie_app.integrations.provider.transport import execute
from calorie_app.modules.ai.configuration import OPENAI_LIMITS, OPENAI_MODEL, configuration
from calorie_app.modules.ai.schemas import CreateMetadata
from calorie_app.modules.energy.service import energy_configuration

IMAGE = bytes.fromhex("ffd8ffd9")
CONFIG = {
    "environment": "development",
    "live_authorized": True,
    "api_key": "fake-unit-test-key",
    "model": OPENAI_MODEL,
    "rest_profile_version": openai.OPENAI_REST_PROFILE_VERSION,
}


def completion(*, finish_reason="stop", refusal=None, content=None, prompt=900):
    return {
        "object": "chat.completion",
        "model": OPENAI_MODEL,
        "choices": [
            {
                "finish_reason": finish_reason,
                "message": {
                    "role": "assistant",
                    "refusal": refusal,
                    "content": json.dumps(sample_food()) if content is None else content,
                },
            }
        ],
        "usage": {"prompt_tokens": prompt, "completion_tokens": 400, "total_tokens": prompt + 400},
    }


def test_openai_live_requires_opt_in_and_key():
    settings = Settings(
        _env_file=None,
        database_url="postgresql+psycopg://localhost/test",
        environment="production",
        ai_provider="openai",
        ai_openai_live_enabled=False,
        openai_api_key="",
    )
    assert configuration(settings).reason == "ai_live_confirmation_required"
    settings.ai_openai_live_enabled = True
    assert configuration(settings).reason == "ai_credentials_unavailable"
    settings.openai_api_key = SecretStr(CONFIG["api_key"])
    cfg = configuration(settings)
    assert cfg.reason is None
    assert cfg.limits == OPENAI_LIMITS
    assert cfg.profile["provider"] == "openai"
    assert cfg.profile["model"] == OPENAI_MODEL
    assert "api_key" not in cfg.profile
    assert CONFIG["api_key"] not in repr(cfg)
    energy = energy_configuration(settings)
    assert energy.reason is None
    assert energy.transport["purpose"] == "energy_adjustment"
    assert energy.limits == OPENAI_LIMITS
    settings.environment = "test"
    assert configuration(settings).reason == "ai_live_confirmation_required"
    assert (
        CreateMetadata.model_validate(
            {
                "consent": {
                    "accepted": True,
                    "notice_version": "food-photo-notice-v1",
                    "provider": "openai",
                    "scope": "this_photo",
                }
            }
        ).consent.provider
        == "openai"
    )


def test_synthetic_mock_is_available_only_outside_production():
    settings = Settings(
        _env_file=None,
        database_url="postgresql+psycopg://localhost/test",
        environment="production",
        ai_provider="mock",
    )
    assert configuration(settings).reason == "ai_unavailable"
    settings.environment = "development"
    assert configuration(settings).reason is None


def test_openai_preflight_in_disposable_subprocess_is_local():
    outcome = execute("openai", "countTokens", IMAGE, CONFIG, 10)
    assert outcome.code == "ok"
    assert outcome.sent is False
    assert outcome.token_count == openai.INPUT_TOKEN_LIMIT


def test_openai_http_request_and_valid_result(monkeypatch):
    def handle(request):
        requests.append(request)
        assert str(request.url) == openai.ENDPOINT
        assert request.headers["authorization"] == "Bearer fake-unit-test-key"
        body = json.loads(request.content)
        assert body["store"] is False
        assert body["service_tier"] == "default"
        assert body["max_completion_tokens"] == openai.OUTPUT_TOKEN_LIMIT
        assert body["response_format"]["json_schema"]["strict"] is True
        image = body["messages"][1]["content"][0]["image_url"]
        assert image == {"url": "data:image/jpeg;base64,/9j/2Q==", "detail": "high"}
        return httpx.Response(
            200,
            headers={"content-type": "application/json"},
            stream=httpx.ByteStream(json.dumps(completion()).encode("utf-8")),
        )

    requests = []
    monkeypatch.setattr(openai.httpx, "HTTPTransport", lambda **_: httpx.MockTransport(handle))
    result = openai.rest_call("generateContent", IMAGE, CONFIG, 30)
    assert result.code == "ok"
    assert result.result.items[0].name == sample_food()["items"][0]["name"]
    assert result.total_tokens == 1300
    assert len(requests) == 1


def test_openai_energy_sends_only_aggregates_and_validates_text(monkeypatch):
    aggregates = {"proposed": "2700", "weight_days": 4, "state": "ready"}
    explanation = {
        "explanation": "Zebrane dane uzasadniają propozycję.",
        "uncertainty": "medium",
        "suggested_class": None,
    }

    def handle(request):
        requests.append(request)
        body = json.loads(request.content)
        assert json.loads(body["messages"][1]["content"]) == aggregates
        schema = body["response_format"]["json_schema"]["schema"]
        assert schema["additionalProperties"] is False
        assert set(schema["required"]) == set(explanation)
        return httpx.Response(
            200,
            headers={"content-type": "application/json"},
            stream=httpx.ByteStream(
                json.dumps(completion(content=json.dumps(explanation))).encode("utf-8")
            ),
        )

    requests = []
    config = CONFIG | {"purpose": "energy_adjustment"}
    monkeypatch.setattr(openai.httpx, "HTTPTransport", lambda **_: httpx.MockTransport(handle))
    assert execute("openai", "countTokens", aggregates, config, 10).token_count == 8192
    result = openai.rest_call("generateContent", aggregates, config, 30)
    assert result.code == "ok" and result.result.model_dump() == explanation
    assert len(requests) == 1
    rejected = openai.rest_call(
        "generateContent", aggregates | {"owner_id": "forbidden"}, config, 30
    )
    assert rejected.code == "provider_unavailable" and not rejected.sent
    assert len(requests) == 1
    wrong_shape = completion(content=json.dumps(explanation | {"proposed": "1900"}))
    outcome = openai.parse_response(json.dumps(wrong_shape).encode(), purpose="energy_adjustment")
    assert outcome.code == "provider_result_invalid"


@pytest.mark.parametrize(
    ("status", "code"),
    [(429, "ai_quota_exhausted"), (503, "provider_result_unknown"), (401, "provider_unavailable")],
)
def test_openai_http_error_is_bounded_and_terminal(monkeypatch, status, code):
    def handle(request):
        requests.append(request)
        return httpx.Response(status, content=b"raw upstream error")

    requests = []
    monkeypatch.setattr(openai.httpx, "HTTPTransport", lambda **_: httpx.MockTransport(handle))
    result = openai.rest_call("generateContent", IMAGE, CONFIG, 30)
    assert result.code == code
    assert result.result is None
    assert result.http_status == status
    assert result.sent is True
    assert len(requests) == 1


@pytest.mark.parametrize(
    ("kwargs", "code"),
    [
        ({"refusal": "blocked"}, "provider_safety_block"),
        ({"finish_reason": "length"}, "provider_result_truncated"),
        ({"content": "not JSON"}, "provider_json_invalid"),
        ({"prompt": 8193}, "provider_input_too_large"),
    ],
)
def test_openai_rejects_bad_provider_results(kwargs, code):
    result = openai.parse_response(json.dumps(completion(**kwargs)).encode("utf-8"))
    assert result.code == code
    assert result.result is None
