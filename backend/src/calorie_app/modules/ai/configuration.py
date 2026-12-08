"""AI availability is separate from diary readiness; live is explicitly fail-closed."""

import re
from dataclasses import dataclass, field

from calorie_app.core.errors import DomainError
from calorie_app.modules.ai.prompts import PROMPT_VERSION as LIVE_PROMPT_VERSION
from calorie_app.modules.ai.prompts import SCHEMA_VERSION as LIVE_SCHEMA_VERSION

NOTICE_VERSION = "food-photo-notice-v1"
PREPARATION_VERSION = "food-photo-preparation-v1"
PROMPT_VERSION = "food-photo-prompt-v1"
SCHEMA_VERSION = "food-photo-schema-v1"
REST_PROFILE_VERSION = "gemini-rest-v1beta-2026-10-11"
OPENAI_MODEL = "gpt-5.4-mini-2026-03-17"
OPENAI_PHOTO_MODELS = frozenset({OPENAI_MODEL, "gpt-5.4-2026-03-05"})
OPENAI_REST_PROFILE_VERSION = "openai-chat-completions-v1"
# The ledger counts both the local preflight and the outbound generation.
OPENAI_LIMITS = {"rpm": 4, "tpm": 40960, "rpd": 40}


@dataclass(frozen=True)
class AIConfiguration:
    profile: dict
    transport: dict = field(repr=False)
    reason: str | None = None
    limits: dict | None = None


def configuration(settings, *, for_photo=True):
    provider = settings.ai_provider
    if provider not in {"mock", "openai"}:
        raise DomainError(503, "ai_configuration_invalid")
    default_model = {
        "mock": "mock-food-v1",
        "openai": OPENAI_MODEL,
    }
    model = settings.ai_model or default_model[provider]
    if for_photo and provider == "openai" and settings.ai_photo_openai_model:
        model = settings.ai_photo_openai_model
    names = (provider, settings.ai_project_id, model, settings.ai_environment_id)
    if any(re.fullmatch(r"[a-zA-Z0-9._-]{1,100}", value) is None for value in names):
        raise DomainError(503, "ai_configuration_invalid")
    profile = {
        "provider": provider,
        "model": model,
        "pool_scope": ":".join(names),
        "prompt_version": PROMPT_VERSION if provider == "mock" else LIVE_PROMPT_VERSION,
        "schema_version": SCHEMA_VERSION if provider == "mock" else LIVE_SCHEMA_VERSION,
        "preparation_version": PREPARATION_VERSION,
        "rest_profile_version": (
            OPENAI_REST_PROFILE_VERSION if provider == "openai" else REST_PROFILE_VERSION
        ),
        "mock_scenario": settings.ai_mock_scenario if provider == "mock" else None,
    }
    transport = {**profile, "environment": settings.environment}
    if provider == "mock":
        reason = "ai_unavailable" if settings.environment == "production" else None
        return AIConfiguration(profile, transport, reason)
    if model not in (OPENAI_PHOTO_MODELS if for_photo else {OPENAI_MODEL}):
        raise DomainError(503, "ai_configuration_invalid")
    if not settings.ai_openai_live_enabled or settings.environment == "test":
        return AIConfiguration(profile, transport, "ai_live_confirmation_required")
    limits = OPENAI_LIMITS.copy()
    key = settings.openai_api_key
    if key is None or re.fullmatch(r"[!-~]{1,4096}", key.get_secret_value()) is None:
        return AIConfiguration(profile, transport, "ai_credentials_unavailable", limits)
    transport.update(api_key=key.get_secret_value(), live_authorized=True)
    return AIConfiguration(profile, transport, limits=limits)
