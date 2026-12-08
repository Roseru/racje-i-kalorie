"""Validated transient matching shares E6 identity and response semantics."""

import hashlib
import re
from decimal import Decimal
from uuid import uuid4

from calorie_app.modules.ai import repository as repo
from calorie_app.modules.catalog.matching import (
    MatchingIdentity,
    high_match,
    match_reasons,
    matching_from_snapshot,
    matching_response,
    missing_identity_fields,
    normalize_text,
)
from calorie_app.modules.catalog.nutrition import calculate
from calorie_app.modules.catalog.validation import canonical

# Comparable foods in USDA FoodData Central, per 100 g, in field order below.
# 2707280: Egg Salad Sandwich. 173424: hard-boiled egg. NDB 09040: raw banana.
REFERENCE_ESTIMATES = (
    (
        re.compile(
            r"(?:kanapka|ciabatta|bagietka|bułka) z "
            r"(?:jajkiem(?: w plasterkach)?|pastą jajeczną)"
            r"(?: i (?:majonezem|szczypiorkiem|sałatą))*(?: \d{1,4} g)?"
        ),
        ("260", "10", "16.6", "17.1"),
    ),
    (re.compile(r"jajk[oa] (?:gotowane )?na twardo"), ("155", "12.6", "10.6", "1.1")),
    (re.compile(r"banan(?: surowy)?"), ("89", "1.09", "0.33", "22.84")),
)
NUTRIENT_NAMES = {
    "energy_kcal": "kcal",
    "protein_g": "białko",
    "fat_g": "tłuszcz",
    "carbs_g": "węglowodany",
}


def estimate_missing_nutrition(item):
    nutrition = item["nutrition_per_100"]
    missing = {key for key, value in nutrition.items() if value is None}
    if not missing:
        return
    estimates = {}
    sources = []
    macros = ("protein_g", "fat_g", "carbs_g")
    if "energy_kcal" in missing and all(nutrition[key] is not None for key in macros):
        amounts = [Decimal(nutrition[key]) for key in macros]
        if sum(amounts) <= 100:
            protein, fat, carbs = amounts
            estimates["energy_kcal"] = canonical(4 * protein + 9 * fat + 4 * carbs)
            sources.append("przeliczenie makroskładników")
    if item["basis_unit"] == "g":
        name = normalize_text(item["name"])
        for pattern, values in REFERENCE_ESTIMATES:
            if not pattern.fullmatch(name):
                continue
            reference = dict(zip(NUTRIENT_NAMES, values, strict=True))
            # A distinctly different known nutrient suggests a different recipe.
            if any(
                value is not None
                and abs(Decimal(value) - Decimal(reference[key])) > Decimal(reference[key]) / 2
                for key, value in nutrition.items()
            ):
                break
            additions = {
                key: value for key, value in reference.items() if key in missing - estimates.keys()
            }
            if additions:
                estimates.update(additions)
                sources.append("porównywalny produkt z USDA FoodData Central")
            break
    if estimates:
        nutrition.update(estimates)
        nutrients = ", ".join(NUTRIENT_NAMES[key] for key in NUTRIENT_NAMES if key in estimates)
        item["notes"] = [*item["notes"][:4], f"Szacunek ({nutrients}): {', '.join(sources)}."]
        if item["uncertainty"] == "low":
            item["uncertainty"] = "medium"


def transient_matches(session, item):
    identity = MatchingIdentity(
        names=(normalize_text(item.name),),
        identity=item.identity.model_dump(mode="json"),
        basis_unit=item.basis_unit,
        energy_kcal=item.nutrition_per_100.energy_kcal,
    )
    rows = repo.call(
        session,
        "SELECT app.e7_match_candidates(:names,:hashes,:key,CAST(:identity AS jsonb),"
        ":basis,:energy,:density)",
        names=list(identity.names),
        hashes=[hashlib.sha256(name.encode()).hexdigest() for name in identity.names],
        key=identity.identity_key if not missing_identity_fields(identity) else None,
        identity=repo.encoded(identity.normalized_identity),
        basis=identity.basis_unit,
        energy=identity.energy_kcal,
        density=identity.density_g_per_ml,
    )
    candidates = {}
    high = []
    counts = {"community": 0, "official": 0}
    for row in rows:
        other = matching_from_snapshot(row, row["identity"])
        candidate = {
            "product": row["product"],
            "provenance": row["provenance"],
            "reasons": match_reasons(identity, other),
            "high_confidence": high_match(identity, other),
        }
        if row["high_selector"] and candidate["high_confidence"]:
            high.append(candidate)
        elif not row["high_selector"]:
            counts[row["provenance"]] += 1
            key = row["product"]["product_id"]
            if key not in candidates or row["provenance"] == "community":
                candidates[key] = candidate
    values = [candidates[key] for key in sorted(candidates)]
    return matching_response(identity, high, values, len(values) > 20 or max(counts.values()) > 20)


def proposal(session, result, model_version, *, estimate_missing=False):
    items = []
    for item in result.items:
        items.append(
            {
                **item.model_dump(mode="json"),
                "component_id": str(uuid4()),
                "matches": transient_matches(session, item),
            }
        )
        if estimate_missing:
            estimate_missing_nutrition(items[-1])
    totals = calculate(
        {
            **item,
            "amount": item["quantity"]["amount"],
            "unit": item["quantity"]["unit"],
            "density_g_per_ml": None,
        }
        for item in items
    )
    value = {
        "items": items,
        "notes": result.notes,
        "totals": totals,
        "model_version": model_version,
        "formula_version": "nutrition_v1",
    }
    if len(repo.encoded(value).encode()) > 1024 * 1024:
        raise ValueError("provider_result_invalid")
    return value
