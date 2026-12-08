import json

import httpx
import pytest
from pydantic import SecretStr

from calorie_app.core.config import Settings
from calorie_app.integrations import openai
from calorie_app.integrations.provider.mock import sample_food
from calorie_app.integrations.provider.transport import execute
from calorie_app.modules.ai.configuration import OPENAI_LIMITS, OPENAI_MODEL, configuration
from calorie_app.modules.ai.food_analysis import proposal
from calorie_app.modules.ai.result import ProviderFoodResult
from calorie_app.modules.ai.schemas import CreateMetadata, Proposal
from calorie_app.modules.energy.service import energy_configuration

IMAGE = bytes.fromhex("ffd8ffd9")
CONFIG = {
    "environment": "development",
    "live_authorized": True,
    "api_key": "fake-unit-test-key",
    "model": OPENAI_MODEL,
    "rest_profile_version": openai.OPENAI_REST_PROFILE_VERSION,
}


def completion(*, finish_reason="stop", refusal=None, content=None, prompt=900, model=OPENAI_MODEL):
    return {
        "object": "chat.completion",
        "model": model,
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
    assert cfg.profile["prompt_version"] == "food-photo-prompt-v2"
    assert "api_key" not in cfg.profile
    assert CONFIG["api_key"] not in repr(cfg)
    energy = energy_configuration(settings)
    assert energy.reason is None
    assert energy.transport["purpose"] == "energy_adjustment"
    assert energy.limits == OPENAI_LIMITS
    settings.ai_photo_openai_model = "gpt-5.4-2026-03-05"
    assert configuration(settings).profile["model"] == "gpt-5.4-2026-03-05"
    assert energy_configuration(settings).profile["model"] == OPENAI_MODEL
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


@pytest.mark.parametrize("model", [OPENAI_MODEL, "gpt-5.4-2026-03-05"])
def test_openai_http_request_and_valid_result(monkeypatch, model):
    proposal = sample_food()
    item = proposal["items"][0]
    item["name"] = "Kurczak z sosem"
    item["nutrition_per_100"] = {
        "energy_kcal": "170",
        "protein_g": "16",
        "fat_g": "7",
        "carbs_g": None,
    }
    item["notes"] = [
        "Energia i białko z etykiety, tłuszcz oszacowany. Brak danych o węglowodanach."
    ]

    def handle(request):
        requests.append(request)
        assert str(request.url) == openai.ENDPOINT
        assert request.headers["authorization"] == "Bearer fake-unit-test-key"
        body = json.loads(request.content)
        assert body["model"] == model
        assert body["store"] is False
        assert body["service_tier"] == "default"
        assert body["max_completion_tokens"] == openai.OUTPUT_TOKEN_LIMIT
        assert body["response_format"]["json_schema"]["strict"] is True
        developer_message = body["messages"][0]
        assert developer_message["role"] == "developer"
        prompt = developer_message["content"]
        assert "pisz naturalną polszczyzną" in prompt
        assert "Dla nazwy i składu pierwszeństwo ma czytelna etykieta właściwego produktu" in prompt
        assert "Nie dodawaj niewidocznego mięsa" in prompt
        assert (
            prompt.index("Najpierw użyj czytelnej tabeli")
            < prompt.index("podaj rozsądne przybliżenia")
            < prompt.index("Użyj null tylko dla pól")
        )
        assert "w polskiej uwadze wskaż, które pola są szacunkowe" in prompt
        image = body["messages"][1]["content"][0]["image_url"]
        assert image == {"url": "data:image/jpeg;base64,/9j/2Q==", "detail": "high"}
        return httpx.Response(
            200,
            headers={"content-type": "application/json"},
            stream=httpx.ByteStream(
                json.dumps(completion(content=json.dumps(proposal), model=model)).encode("utf-8")
            ),
        )

    requests = []
    monkeypatch.setattr(openai.httpx, "HTTPTransport", lambda **_: httpx.MockTransport(handle))
    result = openai.rest_call("generateContent", IMAGE, CONFIG | {"model": model}, 30)
    assert result.code == "ok"
    parsed = result.result.items[0].model_dump(mode="json")
    assert parsed["name"] == item["name"]
    assert parsed["nutrition_per_100"] == item["nutrition_per_100"]
    assert list(parsed["notes"]) == item["notes"]
    assert result.total_tokens == 1300
    assert result.model_version == model
    assert len(requests) == 1


@pytest.mark.parametrize(
    ("name", "known", "expected_per_100", "expected_total"),
    [
        ("Kanapka z jajkiem w plasterkach", {}, ("260", "10"), ("572", "22")),
        ("Banan", {}, ("89", "1.09"), ("195.8", "2.398")),
        ("Kanapka z jajkiem", {"energy_kcal": "240"}, ("240", "10"), ("528", "22")),
        ("Nieznana kanapka", {"protein_g": "0"}, (None, "0"), ("0", "0")),
        (
            "Dowolna potrawa",
            {"protein_g": "10", "carbs_g": "5", "fat_g": "0"},
            ("60", "10"),
            ("132", "22"),
        ),
    ],
)
def test_photo_proposal_estimates_only_supported_nutrition(
    monkeypatch, name, known, expected_per_100, expected_total
):
    from calorie_app.modules.ai import food_analysis

    value = sample_food()
    item = value["items"][0]
    item["name"] = name
    item["quantity"] = {"amount": "220", "unit": "g"}
    item["nutrition_per_100"] = dict.fromkeys(item["nutrition_per_100"]) | known
    monkeypatch.setattr(
        food_analysis,
        "transient_matches",
        lambda *_: {
                "decision": "new_product",
            "existing_product": None,
            "candidates": [],
            "missing_identity_fields": [],
            "truncated": False,
        },
    )
    original = ProviderFoodResult.model_validate(value)
    calculated = Proposal.model_validate(
        proposal(None, original, OPENAI_MODEL, estimate_missing=True)
    ).model_dump(mode="json")
    calculated_item = calculated["items"][0]
    keys = ("energy_kcal", "protein_g")
    assert tuple(calculated_item["nutrition_per_100"][key] for key in keys) == expected_per_100
    assert tuple(calculated["totals"][key]["known_sum"] for key in keys) == expected_total
    original_nutrition = original.items[0].model_dump(mode="json")["nutrition_per_100"]
    assert original_nutrition == item["nutrition_per_100"]
    filled = any(
        key not in known and result is not None
        for key, result in zip(keys, expected_per_100, strict=True)
    )
    assert any("Szacunek" in note for note in calculated_item["notes"]) is filled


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
