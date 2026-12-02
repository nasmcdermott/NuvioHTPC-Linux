# Watch-Next Feed — spec, draft v1 (M0 freeze)

Status: **draft v1, frozen for M1 integration**. Nuvio HTPC is the reference producer; the
Plasma Bigscreen "Watch Next" home row (`plasma-bigscreen-dx`) is the reference consumer. Changes
after M1 require a `version` bump and a dated note at the bottom of this file. Companion docs:
[universal-recommendations-research.md](universal-recommendations-research.md) (evidence) and
[universal-recommendations-design.md](universal-recommendations-design.md) (plan).

Machine-readable artifacts live beside this file:

- Schema: [`docs/watch-next/schema-v1.json`](watch-next/schema-v1.json)
- Sample + edge-case feeds: [`docs/watch-next/examples/`](watch-next/examples/README.md)

## 0. Privacy stance

Watch data is sensitive and this spec is **local-first by construction**: the default transports
(a file in the user's state directory, or a server bound to `127.0.0.1`) never move data off the
device. A producer MAY host its feed remotely; that is the producer's explicit choice, and the
spec imposes no discovery mechanism that would expose feeds without the producer publishing one.

## 1. The one document, three transports

Every transport serves the identical feed document (§3). A producer may implement any subset; a
consumer must read the two local transports and MAY read the third.

| Transport | Where | Serves | Freshness |
| --- | --- | --- | --- |
| **Drop directory** | `~/.local/state/watch-next/<slug>.json` | same-machine consumers watching the directory | file change (inotify/KDirWatch) |
| **HTTP** | `GET {base}/v1/watch-next.json` | any consumer with the base URL | consumer polling |
| **Remote URL** | producer's choice (hosted service) | any consumer configured with the URL | consumer polling |

### 1.1 Drop directory

- Path: `~/.local/state/watch-next/` (XDG state dir; `$XDG_STATE_HOME/watch-next/`). One file per
  producer: `<slug>.json`.
- **Slug**: lowercase ASCII `[a-z0-9-]+`, one word identifying the producer (`nuvio.json`,
  `jellyfin-home.json`). A producer owning several instances appends a disambiguator
  (`plex-server-a.json`).
- **Writes MUST be atomic**: write a complete temporary file in the same directory (e.g.
  `<slug>.json.tmp.<pid>` or a dotfile), then `rename(2)` it over the target. A consumer must
  therefore never observe a partial document. Dotfiles and files ending in `.tmp*` are invisible to
  consumers.
- **Coexistence**: one file per producer means producers never arbitrate with each other.
- **Errors are per-file**: one malformed or stale file never affects the others.

### 1.2 HTTP

- Endpoint: `GET /v1/watch-next.json` on a fixed default port chosen by the producer (reference
  producer Nuvio uses `11570`), answering `application/json`.
- **CORS MUST be open** (`Access-Control-Allow-Origin: *`) on every route, following the Stremio
  addon-protocol rule, so a browser-based or QML consumer is never blocked.
- Default bind `127.0.0.1` only. A producer MAY bind wider; if it does, it MUST enable the token
  (§2.4).

### 1.3 mDNS announcement (optional, for HTTP feeds)

- Service type: **`_watchnext._tcp`** (KDNSSD: `_watchnext._tcp.local`).
- TXT records (all optional, unknown keys ignored):
  - `path=/v1/watch-next.json` — the feed path (defaults to this value).
  - `token=1` — a bearer token is required (§2.4); `token=0` or absent means none.
  - `name=Nuvio HTPC` — human-readable instance display name.
- Service name SHOULD be the producer slug (`nuvio`), instance name the human name.

### 1.4 Auth (optional, HTTP/mDNS only)

The drop directory has no auth — filesystem permissions are the boundary. HTTP feeds on loopback
MAY require a bearer token; wider binds MUST. The token is a random per-install string persisted
by the producer beside its own config; it is distributed to consumers out of band (pairing step,
config file), never through the feed or TXT record. Requests carry
`Authorization: Bearer <token>`; a feed without it answers `401`.

## 2. Feed document

```json
{
  "spec": "watch-next",
  "version": 1,
  "updatedAtMs": 1796067109000,
  "cards": [ … ]
}
```

- `spec` (required, constant `"watch-next"`): lets a consumer reject unrelated JSON that shares
  the directory.
- `version` (required, integer `1`): consumers must accept any document whose major version they
  know and **should attempt a lenient parse of unknown versions** — §4's leniency rules are the
  forward-compatibility mechanism.
- `updatedAtMs` (required): when the producer last regenerated the document. A consumer may use it
  to discard a feed that stopped updating (staleness policy is consumer-side).
- `cards` (required, array, possibly empty): the row. Empty array is valid and means "nothing to
  show"; consumers should collapse or hide the row rather than render an empty one.

## 3. Card

Required fields: `id`, `kind`, `type`, `title`, `deepLink`. Everything else optional but
recommended. Unknown fields are non-fatal (§4).

```json
{
  "id": "tt0944947:S02E05",
  "kind": "continue",
  "type": "episode",
  "title": "The Red Dragon and the Gold",
  "ids": { "imdb": "tt0944947", "tmdb": "188927" },
  "series": { "id": "tt0944947", "title": "House of the Dragon" },
  "episode": { "season": 2, "number": 5, "title": "The Red Dragon and the Gold" },
  "artwork": {
    "poster": "https://…/poster.jpg",
    "thumb": "https://…/still.jpg",
    "background": "https://…/backdrop.jpg",
    "logo": "https://…/logo.png"
  },
  "positionMs": 834000,
  "durationMs": 3720000,
  "lastEngagementAtMs": 1796067009000,
  "deepLink": "nuvio://play?type=series&id=tt0944947&video=tvdb-…&provider=torrentio",
  "provider": { "name": "Torrentio + Real-Debrid" },
  "expiresAtMs": 2200000000000
}
```

| Field | Type | Meaning | Precedent |
| --- | --- | --- | --- |
| `id` | string | **Stable identity** for one title (or one episode). Same id = same card, across republishes; consumers update in place rather than re-append. Namespaced per producer is fine (`nuvio:…`) but cross-producer matching uses `ids`, not `id`. | Android `INTERNAL_PROVIDER_ID` |
| `kind` | string | One of `continue`, `next`, `new`, `watchlist`. Unknown values are non-fatal: render with a generic badge or skip, never crash. | Android `WATCH_NEXT_TYPE_CONTINUE/NEXT/NEW/WATCHLIST` |
| `type` | string | `movie`, `series`, or `episode`. Unknown values treated like unknown `kind`. | Stremio meta types |
| `title` | string | Display title. For episodes, the episode title; `series.title` carries the show name. | Android `Title` |
| `ids` | object | Provider-prefixed portable ids (`imdb`, `tmdb`, `tvdb`, producer-defined keys allowed). The cross-feed dedup key. | Plex `Guid` `imdb://tt…` |
| `series`, `episode` | objects | Up-next linkage. Consumers should show at most one card per `series.id` per feed (§5). | Android's one-episode-per-series rule |
| `artwork` | object | `poster` (2:3 portrait), `thumb` (16:9 landscape still), `background` (16:9 backdrop), `logo` (transparent wordmark for a hero that displays media logos — for `episode` cards this SHOULD be the **series'** title treatment, since the hero shows the show over the still; absent is normal; the card's title text is the fallback). Absent artwork is normal; consumers need a fallback tile. | Android `PosterArtUri` + aspect; Stremio `poster`; Nuvio/Jellyfin clear-art `logo` |
| `positionMs`, `durationMs` | integers | Resume point and total runtime, **milliseconds**. Progress bar = position/duration. `positionMs ≥ durationMs` (completed) SHOULD not be published; consumers must tolerate it (treat as fully watched or skip, never crash). Absent position with present duration = unstarted/`next`. | Plex `viewOffset`; Fire TV (ms); Kodi is seconds, Jellyfin ticks — consumers convert |
| `lastEngagementAtMs` | integer | When the user last engaged. Consumers sort rows by this, descending. | Android `LastEngagementTimeUtcMillis` |
| `deepLink` | string | **The selection action**: opening this URI must reach the content, playing at `positionMs` where the scheme supports a time hint. Any scheme is conformant — `nuvio://…`, `plex://…`, or an `https://` web-player URL. No registration is implied beyond what the target platform already provides. For an unstarted episode (`next`/`new`, no `positionMs`) a `nuvio://play` link carries explicit `season`/`episode` coordinates so the target plays that episode directly instead of degrading to the title page (§7 changelog, 2026-11-30). | Android `INTENT_URI` (replayed on selection) |
| `genres` | array of strings | Genre labels for non-episode cards; producers cap at ~3 in practice, consumers choose what to show. Additive optional field. | streaming-row tile labelling |
| `releaseYear` | integer | Release year for non-episode cards. Additive optional field. | streaming-row tile labelling |
| `summary` | string | Short synopsis for a hero that displays one (Android's short description, Stremio's `description`). Producers keep it short; absent is normal. Additive optional field. | Android `SHORT_DESCRIPTION`; Stremio `description` |
| `provider` | object | Human-readable origin of the card (`name`; optional `url`, `id`, `icon` — an icon-theme name or `https://` URL a consumer's source badge can show; the producer's own desktop icon id is the natural value for its own cards). Display-only hint. | — |
| `expiresAtMs` | integer | After this, the card is stale even if the feed stopped updating. Producers SHOULD set it for time-sensitive cards; consumers SHOULD prune expired cards. | Fire TV event timestamp; Stremio `cacheMaxAge` |

## 4. Leniency rules (the forward-compatibility mechanism)

Both sides implement these identically; they are normative for consumers:

1. **Unknown fields** on the document or a card: ignore.
2. **Unknown `kind`/`type` values**: render generically or skip the card — never fail the feed.
3. **Missing optional fields**: render with fallbacks (no artwork → tile; no position → unstarted).
4. **Malformed JSON file/document**: skip that file/feed entirely; the rest of the row survives.
5. **A card that fails its required-field check**: skip the card, keep the feed's other cards.
6. **Never crash the row.** A consumer's worst-case behaviour on bad input is an empty or reduced
   row.

Producers are held to the stricter side: a producer MUST emit schema-valid documents (validated
against `schema-v1.json` in CI), atomically written (§1.1).

## 5. Row semantics (advisory, not normative for conformance)

Content policy follows Android TV's published guidance, as recommendations so rows look right
everywhere:

- Only publish titles the user actually engaged with inside the producer (the 2-minute engagement
  floor: below ~2 minutes of playback, or 1 minute after an introduction completes, an episode is
  not a "continue" card).
  - **Amended 2026-12-02** — the engagement floor is a producer MAY, not a MUST. The strongest
    signal a producer has is the row it already renders for the user, and a feed that re-filters
    that row by its own rules diverges from what the user sees (the live case: a 66-second episode
    sat in the producer's row while the feed had no card for the series). The reference producer
    publishes its own continue row's aggregate 1:1 — same entries, same order — and applies no
    additional floor. Consumers already render what they are given; the row the user compares
    against is the producer's own UI.
- At most one card per series **per kind** in a feed: the most recent `continue`, else the `next`
  episode. (Amended from "per feed" when consumers began rendering kinds as separate rows — the
  rule's purpose is that a row never shows two episodes of one show, and a series being watched is
  exactly when its `next` card matters. Consumers dedup per kind accordingly.)
- Completed items (≥ ~90% watched) leave the row; the `next` episode may take their place.
- Publish promptly after playback ends (Android's 5-second publish latency) — the drop-directory
  transport makes this a file write; HTTP producers republish on progress change and exit.
- Order: `lastEngagementAtMs` descending, newest first.
- Consumers dedup across feeds by `ids` (any matching key); the winning card is the most recent
  `lastEngagementAtMs`. Ordering, capping and staleness pruning are consumer decisions.

## 6. Conformance

A conformant **producer**: serves a document validating against the published schema, on at least
one transport, with §1.1 atomicity for file writes, §4's strictness, and §5 as recommended policy.

A conformant **consumer**: reads drop-directory feeds leniently (§1.1, §4), never crashes on bad
input, opens `deepLink` via the platform's URI mechanism without resolution logic of its own, and
degrades gracefully with empty/absent feeds.

## 7. Coordination (living section)

- **Producer/reference implementation**: Nuvio HTPC (this repo) — stages in
  `universal-recommendations-design.md`; owns this spec, the schema, and fixtures.
- **Reference consumer**: `plasma-bigscreen-dx` — Watch Next row in the Bigscreen homescreen
  (C++ model + QML delegate), `KDirWatch` on the drop directory, `xdg-open`/KIO for activation,
  KDNSSD for M2.
- **Contract state**: v1 frozen for M1 (schema + fixtures published with this file).
- **Open questions**: none blocking M1. M2 confirmations (mDNS, HTTP token) are pinned in §1.2–§4
  and may be revised before M2 with a dated note.
- **Message notes**: coordination messages are nudges; this file and the fixtures are the source
  of truth. Test feeds flow both ways (producer hardens against consumer's deliberately weird
  fixtures; consumer builds against the published fixtures without needing a runnable Nuvio).

### Change log

- 2026-12-02 — §5 amended: the 2-minute engagement floor is a producer MAY; the reference producer
  publishes its own continue row's aggregate 1:1 (same entries, same order — barely-started
  progress stays, a completed series' newest state is its next-up seed, the day cap applied)
  instead of re-filtering it, so feed cards match the producer's own UI by construction.

- 2026-12-01 — §3 amended: `artwork.logo` for `episode` cards is the **series'** title treatment
  (the hero shows the show's wordmark over the episode still), sourced by the reference producer
  from the same TMDB images endpoint its own hero uses (`movie|tv/{id}/images`,
  `include_image_language=en,null`, best logo by language en → neutral → any), with the warm meta
  cache answering free first. Episode cards still carry no `genres`/`releaseYear`/`summary`.

- 2026-12-01 — §3 amended: `provider` gained optional `icon` (icon-theme name or https URL) so a
  consumer's source badge resolves without guessing from `provider.name`, which is blank on cards
  whose stream carried no addon hint. The reference producer emits its own desktop icon id on
  every card; Waydroid-bridge cards will carry theirs the same way. Additive, no version bump.

- 2026-12-01 — §3 amended: added optional `artwork.logo` (transparent wordmark) and optional
  `summary` (short synopsis) to the card, for consumers whose home screen shows a hero with the
  media logo and a synopsis line, the way the reference producer's own hero does. The producer
  sources both from the same caches it already holds (the Continue Watching enrichment and the
  warm lightweight meta cache), so they cost nothing new. Additive on the open schema with §4
  leniency — no version bump, no consumer change; older consumers ignore both fields.

- 2026-11-30 — §3 amended: producers of `next`/`new` episode cards SHOULD emit a `nuvio://play`
  deep link carrying explicit `season`/`episode` coordinates (plus the optional `title` display
  hint), so the target starts the unstarted episode directly. Rationale from the live row review:
  an unstarted episode has no stored progress, and a coordinate-less link degraded to the title
  page — which read to users as "broken". The params are producer-scheme-specific (the spec never
  parses deep links, §6); `nuvio://meta` remains conformant for cards without playable
  coordinates, and links without coordinates keep the old stored-progress-or-degrade behaviour.
  No field changes; no version bump.

- 2026-11-30 — §5 amended: "one card per series" is now per **kind**, not per feed — consumers
  render kinds as separate rows (a series' `next` card belongs in the Next-Up row even while the
  series also has a `continue` card); consumers dedup per kind. No field changes.

- 2026-11-30 — v1 draft frozen for M1: schema-v1.json + fixtures published; atomic write, slug
  rule, `_watchnext._tcp` + TXT keys, artwork aspect (poster 2:3, thumb/background 16:9) pinned
  from consumer review feedback.
- 2026-11-30 — producer finding (consumer stage-3 rehearsal): an mDNS announcement for a
  loopback-bound server is unreachable — mDNS names resolve to interface addresses, never
  `127.0.0.1`, and cross-machine a loopback bind is unreachable from anywhere. §1.1 and §1.2
  already describe the working pair (same-machine consumers read the drop directory; wider binds
  MUST carry the token), so no contract change: the reference producer ships v1 without an
  announcement, and the announcement returns in the same change as a wider bind (announcing
  `token=1`). Reference implementations: same-machine = drop directory; configured URL = §1.2.
- 2026-11-30 — v1: added optional `genres` and `releaseYear` to the card (requested from the live
  row review: movie cards had no labelling besides an inconsistent provider fallback). Additive on
  an `additionalProperties`-open schema with §4 leniency, so no version bump and no consumer change
  required — the reference consumer already shipped lenient parsing and its own subtitle
  composition. Episodes may carry the fields but producers need not (their subtitle is the
  season/episode line).
- 2026-11-30 — fixture epoch fix (M1 consumer finding): all fixture timestamps had been generated
  one year in the past, so `expiresAtMs` pruning and `updatedAtMs` staleness policies discarded
  them on a 2026 clock. Regenerated relative to the real clock; `expiresAtMs` in fixtures is now
  deliberately far-future (≈2039) so fixtures are time-independent — expiry is tested with a
  purpose-written stale card, not the rendering fixtures. No contract change; §2/§3 examples
  resynced.
