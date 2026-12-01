# Watch-Next Feed fixtures

Fixtures for the spec in [../watch-next-spec.md](../watch-next-spec.md) and the schema in
[../schema-v1.json](../schema-v1.json). Consumers build against these without needing a runnable
producer; producers harden against the edge cases.

| File | What it exercises | Expected consumer behaviour |
| --- | --- | --- |
| `nuvio.json` | the normal case: one of each kind (`continue` episode + movie, `next`, `watchlist`), full artwork, provider, both deep-link families | renders as a healthy row, ordered by `lastEngagementAtMs` |
| `edge/missing-artwork.json` | card with no `artwork`, `https://` web-player deep link | fallback tile; link opens via the platform URI mechanism |
| `edge/episode-only.json` | `type: episode` with no `series` object | renders; consumer falls back to `title` alone (no series subtitle) |
| `edge/completed-position.json` | `positionMs == durationMs` | tolerated — treat as fully watched or skip; never crash (producers should not emit this, §3) |
| `edge/unknown-kind.json` | `kind: "rewatch"` (unknown) alongside a valid card | generic badge or skip the first card; **render the second card** — one bad card never removes the rest. **Intentionally schema-invalid** (consumer-leniency fixture, §4): the schema's strict enum is what producer CI enforces — a *new* kind value requires a schema revision, while consumers must tolerate it regardless |
| `edge/unknown-fields.json` | unknown fields at document, card, and nested levels (`partnerData`, `network`, `palette`, `tier`, `zeta`) | all ignored; card renders normally. `expiresAtMs` is deliberately far-future (2200000000000 ≈ 2039) so the fixture is time-independent — test expiry with your own stale card, not this fixture |
| `edge/malformed.json` | truncated JSON (what a non-atomic write would look like) | skip this file; the rest of the directory's row survives. Producers must never emit it (§1.1 atomicity) |

All fixtures except `malformed.json` and `unknown-kind.json` must validate against
`schema-v1.json`:

```sh
python3 - <<'EOF'
import json, pathlib, jsonschema
schema = json.loads(pathlib.Path("docs/watch-next/schema-v1.json").read_text())
skip = ("malformed", "unknown-kind")
for p in sorted(pathlib.Path("docs/watch-next/examples").rglob("*.json")):
    if any(s in p.name for s in skip): continue
    jsonschema.validate(json.loads(p.read_text()), schema)
    print("ok", p)
EOF
```

(`pip install jsonschema` once for the host running it; CI equivalents belong to each producer.)

Timestamps were regenerated on 2026-11-30 relative to the machine clock — an earlier revision had
epochs one year in the past, which any consumer honouring `expiresAtMs` or an `updatedAtMs`
staleness policy would have pruned or discarded (found by the Bigscreen consumer's M1 run, §7 of
the spec).
