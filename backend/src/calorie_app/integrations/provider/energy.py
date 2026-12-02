"""Text aggregate payload for explanation only; no owner or source records."""

import json

from calorie_app.modules.ai.result import parse_bounded_json
from calorie_app.modules.energy.schemas import Explanation

PROMPT_VERSION = "energy-explanation-v1"
SCHEMA_VERSION = "energy-explanation-v1"
PREPARATION_VERSION = "energy-aggregates-v1"
SYSTEM_PROMPT = (
    "Explain the frozen energy_adjustment_v1 result and its uncertainty. "
    "Do not select or change any energy number, goal, class or account. "
    "Only return explanation, uncertainty, suggested_class. "
    "Any class suggestion is optional and requires a separate user decision."
)
KEYS = frozenset(
    {
        "rule_version",
        "state",
        "complete_days",
        "weight_days",
        "first_median",
        "second_median",
        "proposed",
        "lower",
        "upper",
        "date_from",
        "date_to",
    }
)


def validate_aggregates(value):
    if not isinstance(value, dict) or set(value) - KEYS:
        raise ValueError("invalid energy aggregates")
    # The frozen deterministic backend result is data, never system instructions.
    raw = json.dumps(value, ensure_ascii=False, allow_nan=False).encode("utf-8")
    if len(raw) > 16384:
        raise ValueError("energy aggregate size")
    if parse_bounded_json(raw, max_bytes=16384) != value:
        raise ValueError("invalid energy aggregate wire")
    return value


def parse_explanation(raw):
    return Explanation.model_validate(parse_bounded_json(raw, max_bytes=16384))
