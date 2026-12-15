#!/usr/bin/env python3
"""Build the repository fallback for live official model prices."""
import argparse
import hashlib
import json
import math
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from collections import Counter

ROOT = Path(__file__).resolve().parents[2]
MODELS_URL = "https://models.dev/models.json"
PRICES_URL = "https://models.dev/api.json"
SOURCES = ROOT / "app/src/main/assets/pricing/official_price_sources_v1.json"
OUTPUT = ROOT / "app/src/main/assets/pricing/official_model_pricing_v1.json"
def read(source):
    if str(source).startswith("https://"):
        request = urllib.request.Request(str(source), headers={"User-Agent": "Operit-official-pricing/1"})
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.load(response)
    return json.loads(Path(source).read_text(encoding="utf-8"))


def normalize(value):
    return value.strip().lower().replace("_", "-")


def row_id(key, row):
    value = row.get("id")
    return value if isinstance(value, str) else key


def price(row, key):
    value = row.get(key)
    return float(value) if isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value) and value >= 0 else None


def context_tier(size, row):
    if not isinstance(size, int) or size < 0:
        raise ValueError("invalid context threshold")
    input_price, output_price = price(row, "input"), price(row, "output")
    if input_price is None or output_price is None:
        raise ValueError("context tier missing input/output price")
    cached = price(row, "cache_read")
    return dict(minInputTokens=size, input=input_price, output=output_price,
                cacheRead=input_price if cached is None else cached, cacheWrite=price(row, "cache_write"))


def build_entries(models, providers, sources, previous=()):
    entries = []
    names = {key: row["name"] for key, row in models.items() if row.get("name", "").strip()}
    name_counts = Counter(normalize(name) for name in names.values())
    model_ids = {normalize(key) for key in models}
    short_ids = {normalize(key.rsplit("/", 1)[-1]) for key in models}
    # Official models the API still lists, priced or not: only the others are kept from before.
    listed = set()
    # API names the official API gives a release (even one the model list does not have yet):
    # older releases kept from before never take them back.
    claimed = {
        normalize(row_id(key, row).rsplit("/", 1)[-1])
        for source in set(sources.values())
        for key, row in providers.get(source, {}).get("models", {}).items()
        if isinstance(row, dict) and isinstance(row.get("canonical_model_id"), str)
    }
    # Releases the API serves under another name are official ones even before the model list has
    # them, so they are priced (and never taken for dropped ones) all the same.
    served = {}
    for source in set(sources.values()):
        for row in providers.get(source, {}).get("models", {}).values():
            target = row.get("canonical_model_id") if isinstance(row, dict) else None
            if isinstance(target, str) and "/" in target and normalize(target) not in model_ids:
                served.setdefault(normalize(target), target)
    for official_id in sorted(set(models) | set(served.values())):
        owner, short = official_id.split("/", 1)
        source = sources.get(owner)
        if source is None:
            continue
        rows = providers.get(source, {}).get("models", {})
        named = [
            (key, row) for key, row in rows.items()
            if normalize(short) in {
                normalize(key), normalize(row_id(key, row)),
                normalize(row_id(key, row).rsplit("/", 1)[-1]),
            }
        ]
        # Without a row of its own name, the rows that name it as theirs answer for it (API names
        # such as "deepseek-flash" that move to each new release), when they agree on the price.
        serving = [
            (key, row) for key, row in rows.items()
            if isinstance(row.get("canonical_model_id"), str)
            and normalize(row["canonical_model_id"]) == normalize(official_id)
        ]
        if named or serving:
            listed.add(normalize(official_id))
        if named:
            if len(named) != 1:
                continue
            key, row = named[0]
        elif serving and len({json.dumps(row.get("cost"), sort_keys=True) for _, row in serving}) == 1:
            key, row = serving[0]
        else:
            continue
        cost = row.get("cost", {})
        input_price, output_price = price(cost, "input"), price(cost, "output")
        if input_price is None or output_price is None:
            continue
        cached = price(cost, "cache_read")
        tiers = [
            context_tier(row["tier"]["size"], row)
            for row in cost.get("tiers", []) if row.get("tier", {}).get("type") == "context"
        ]
        if not tiers and isinstance(cost.get("context_over_200k"), dict):
            tiers = [context_tier(200_000, cost["context_over_200k"])]
        if len({tier["minInputTokens"] for tier in tiers}) != len(tiers):
            raise ValueError("duplicate context thresholds")
        aliases = [names[official_id]] if official_id in names \
            and name_counts[normalize(names[official_id])] == 1 \
            and normalize(names[official_id]) not in model_ids \
            and normalize(names[official_id]) != normalize(short) else []
        # The API names it is served under, when no official model has that name itself. Only
        # names sold at its price: one with a price of its own is left unpriced.
        own_cost = json.dumps(row.get("cost"), sort_keys=True)
        for api_key, api_row in serving:
            if json.dumps(api_row.get("cost"), sort_keys=True) != own_cost:
                continue
            api_name = row_id(api_key, api_row).rsplit("/", 1)[-1]
            if normalize(api_name) != normalize(short) and normalize(api_name) not in short_ids \
                    and normalize(api_name) not in model_ids \
                    and normalize(api_name) not in {normalize(alias) for alias in aliases}:
                aliases.append(api_name)
        entries.append(dict(
            provider=owner, model=official_id, billingMode="TOKEN", currency="USD",
            input=input_price, cacheRead=input_price if cached is None else cached,
            cacheWrite=price(cost, "cache_write"), output=output_price, perRequest=None,
            aliases=aliases,
            sourceUrl=PRICES_URL, verifiedAt=None,
            contextTiers=sorted(tiers, key=lambda tier: tier["minInputTokens"]),
        ))
    if not entries:
        raise ValueError("no matching official prices")
    # An API name two official models would both claim names neither.
    claims = Counter(normalize(alias) for entry in entries for alias in set(entry["aliases"]))
    for entry in entries:
        entry["aliases"] = [alias for alias in entry["aliases"] if claims[normalize(alias)] == 1]
    return entries + retired(entries, previous, sources, listed, claimed)


def retired(entries, previous, sources, listed, claimed):
    """
    Releases the official API no longer lists keep their last official price, so past use of them
    is still priced. Their aliases give way to current ones, and to kept ones before them.
    """
    current = {normalize(entry["model"]) for entry in entries}
    taken = current | claimed | {normalize(alias) for entry in entries for alias in entry["aliases"]}
    # A kept release never shares a short name with a current model, which would make that name
    # ambiguous and leave it unpriced.
    short_names = {normalize(entry["model"].rsplit("/", 1)[-1]) for entry in entries}
    kept = []
    for entry in previous:
        model = normalize(entry["model"])
        if model in current or model in listed or entry["provider"] not in sources \
                or normalize(entry["model"].rsplit("/", 1)[-1]) in short_names:
            continue
        current.add(model)
        aliases = [alias for alias in entry["aliases"] if normalize(alias) not in taken]
        taken |= {normalize(alias) for alias in aliases}
        kept.append(dict(entry, aliases=aliases))
    return kept


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--models", default=MODELS_URL)
    parser.add_argument("--prices", default=PRICES_URL)
    parser.add_argument("--output", type=Path, default=OUTPUT)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    existing = read(args.output) if args.output.is_file() else {}
    entries = sorted(build_entries(read(args.models), read(args.prices), read(SOURCES),
                                   existing.get("entries", [])), key=lambda entry: entry["model"])
    canonical = json.dumps(entries, ensure_ascii=False, separators=(",", ":"))
    # Mirrors ModelsDevPricingCatalog.REVISION_PREFIX: catalogs built this way.
    revision = "official2-" + hashlib.sha256(canonical.encode()).hexdigest()[:16]
    generated = (existing.get("generatedAt") if existing.get("revision") == revision else None)
    document = dict(schemaVersion=1, revision=revision,
                    generatedAt=generated or datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
                    entries=entries)
    rendered = json.dumps(document, ensure_ascii=False, indent=2) + "\n"
    if args.check:
        if not args.output.is_file() or args.output.read_text(encoding="utf-8") != rendered:
            raise SystemExit("Official pricing fallback is stale")
    else:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_bytes(rendered.encode("utf-8"))
    print(f"Official prices: {len(entries)}, tiered: {sum(bool(e['contextTiers']) for e in entries)}, revision: {revision}")


if __name__ == "__main__":
    main()
