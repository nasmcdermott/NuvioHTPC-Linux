# Design: a universal Continue Watching / Up Next feed spec (working title: Watch-Next Feed)

Companion to [universal-recommendations-research.md](universal-recommendations-research.md), which
establishes the evidence this plan stands on: the card shape every platform converges on (§1.6,
§4), the open prior art (Stremio, Kodi, Jellyfin, Plex), and the candidate designs it compared
(§3, §5).

## The goal, restated

The API exists so that **other developers** can implement it cheaply, in both roles:

- **A streaming service** (Plex/Jellyfin-class, or anything with a web player) publishes a feed of
  its users' resume points and next-up episodes, with deep links into its own player.
- **A desktop consumer** — a KDE/GNOME widget, a launcher plugin, another HTPC frontend — reads one
  or more feeds and renders an Android-TV-home-style row; selecting a card opens that service's
  content via the deep link.

Nuvio HTPC is the **reference producer** (and, via `nuvio://`, one of the deep-link targets), not
the centre of the design. The centre is a small, versioned, documented spec that a developer can
implement from the doc alone in an afternoon: one GET, plain JSON, no auth on the local read path.

## Pre-existing or new? Why neither pre-existing protocol fits

Every existing protocol fails at least one of the two roles' requirements — this is the research's
§2 and §5 compressed to the developer-cost question:

| Protocol | What a widget dev gets | Why it fails "easy for everyone" |
| --- | --- | --- |
| Stremio addon catalog | REST + JSON, one GET per catalog, CORS-mandated, well documented | Meta previews carry **no position/duration/progress** — the Continue Watching card is unrepresentable without a non-standard extension; deep links are `stremio://`-shaped only; the spec assumes an addon manifest, which a streaming service is not |
| Kodi JSON-RPC | Resume points, in-progress queries, two-way sync, zeroconf | Kodi-shaped: ids are internal database ids (`movieid`), not portable; the surface is a large RPC vocabulary, not a row; no cross-service deep link |
| Jellyfin | The most complete open row surface (resumable filter, NextUp, sessions) | Impersonating it means auth handshake, 100-ns ticks, image routes, version handshake — a service would be building a fake Jellyfin server, and the deep link is still client-constructed |
| Plex | Provider-prefixed ids (`imdb://…`), hub shape, viewOffset ms | Token auth, PMS-shaped XML/JSON hub objects, and the useful parts are documented as PMS endpoints, not a standalone contract |
| Trakt | Open, documented, already cross-media-center | Cloud OAuth + account for what is local data; **carries no deep link** — every consumer re-resolves |
| freedesktop | `x-scheme-handler` (launch half) | **No spec at all exists for the row half** — the gap is real |

So: a **new, tiny spec**, whose vocabulary is deliberately borrowed from the published ones so it
feels familiar — Android's `WATCH_NEXT_TYPE_*` taxonomy for card kinds (§1.2), Plex's
`provider://id` form for portable external ids (§2.4), Stremio's REST-shape and open-CORS rule
(§2.1), milliseconds as the unit (Plex/Fire TV/Stremio; §2.6 of the research). What it adds is the
one field no protocol carries: the **deep link in the card**.

## The spec, at a glance

Versioned JSON over HTTP, plus a file fallback. The two roles see the same document.

### Feed document

`GET {base}/v1/watch-next.json` (or a plain file path) answers:

```json
{
  "spec": "watch-next",
  "version": 1,
  "updatedAtMs": 1764489700000,
  "cards": [ { …card… }, … ]
}
```

### Card (the entire required surface)

```json
{
  "id": "tt0944947:S02E05",
  "kind": "continue",              // continue | next | new | watchlist
  "type": "episode",               // movie | series | episode
  "title": "…",
  "ids": { "imdb": "tt0944947", "tmdb": "…" },
  "artwork": { "poster": "https://…", "thumb": "https://…" },
  "positionMs": 834000,
  "durationMs": 3720000,
  "lastEngagementAtMs": 1764489600000,
  "deepLink": "https://service.example/watch/tt0944947/S02E05?t=834"
}
```

Required: `id`, `kind`, `type`, `title`, `deepLink`. Everything else optional but
recommended — `ids` for cross-feed dedup, artwork/progress for rendering, `series`/`episode`
sub-objects for Up Next correctness (Android's one-episode-per-series rule, §1.2). Unknown fields
and unknown `kind` values are non-fatal — the spec's forward-compatibility rule, and the reason
services can add extensions without coordination. A published JSON Schema file is part of the
deliverable; conformance is "validates against the schema + serves the required fields."

### Discovery, per role

- **Machine-local services** (HTPCs, desktop players): the service is discoverable over mDNS as
  `_watchnext._tcp` with a TXT record carrying `path=/v1/watch-next.json` and `token=1` when auth
  is enabled. This is Kodi's zeroconf pattern (§2.2) with one service name; a widget dev who
  already speaks mDNS needs nothing else.
- **Hosted services**: the feed is just a URL. Discovery for them is out of the spec's way — a
  widget is configured with a feed URL the way an RSS reader is configured with a feed. The spec
  defines the document, not the signup.
- **The drop directory** (first-class transport, not a fallback): producers write
  `~/.local/state/watch-next/<provider>.json` — one file per provider, so co-installed apps never
  fight over one file — and consumers watch the directory (KDirWatch/inotify) instead of polling.
  Same document as HTTP, so a producer can do both and a consumer can read either. This is the
  cheapest producer implementation (a service with no HTTP surface, a media library app, a
  single-user machine), it recovers most of push's freshness without a server, and privacy is the
  filesystem itself: the data never leaves the device. Limits, stated honestly: same-machine only,
  and a hosted streaming service cannot use it — their feed is a URL, which is why the two
  transports coexist. Nuvio's stage 1 ships this way.

### Semantics the spec pins down

- `positionMs`/`durationMs` in milliseconds; progress bar = position/duration.
- Card identity: `id` is stable per title+episode so consumers update in place and dedup across
  feeds (two services reporting the same `ids.imdb` are the same show — the consumer chooses which
  card wins, e.g. most recent `lastEngagementAtMs`).
- Deep link contract: "opening this URI must reach the content, playing at `positionMs` where the
  scheme supports a time hint." No requirement that the link be a native app scheme — a web
  `https://` player URL is a fully conformant deep link, which is what makes it implementable by a
  streaming service without shipping a desktop app.
- Eligibility is advisory, not normative: the spec cites Android's rules (2-minute floor, one
  episode per series, prune completed) as recommended policy so rows look right, but conformance
  does not reject a feed that ignores them.
- No auth on the read path for local feeds (loopback + open CORS, Stremio's rule); a token is
  available (bearer, discovered via the `token=1` TXT flag) for the rare case a feed leaves
  loopback.

## Nuvio's part (the reference implementation)

Stages, each independently verifiable and green — unchanged in substance from the first pass, now
scoped as "produce a spec-conformant feed":

**Stage 1 — schema + file producer.** **Done (2026-11-30; joint-tested live):** commonMain
`features/recommendationsfeed/`: mapper from the existing aggregate
(`WatchProgressUiState.continueWatchingEntries` — the input the Home row renders) to spec cards;
eligibility policy as a pure function (2-minute rule, one episode per series, existing 90%
completed prune, `lastEngagementAtMs` ordering, 20-card cap). DesktopMain writes
`~/.local/state/watch-next/nuvio.json` atomically (spec §1.1) on progress change, off by default
(`NUVIO_WATCHNEXT_FEED=1` or the stored toggle until the Settings row exists). Scope note: Next-Up cards
**done (2026-11-30)** — `next`/`new` cards map from `ContinueWatchingEnrichmentCache.getNextUpSnapshot()`,
the same cache the Home row reads, so no machinery is duplicated; unaired items are skipped,
release alerts publish as `new`, and episode cards deep-link to `nuvio://play` **with explicit
season/episode coordinates** (amended 2026-11-30 after the live row review: the title-page
degrade for unstarted episodes read to users as "broken") — the link names the exact episode, so
the player starts it directly instead of falling through stored progress to the series' newest
session. Cards without coordinates (season-level release alerts) stay on `nuvio://meta`. Spec §5
amended to one-card-per-series **per kind**; §7 changelog records the deep-link amendment.

**Stage 2 — `nuvio://play` deep link.** **Done (2026-11-30):** `AppDeepLink.Play` + parser +
`buildPlayDeepLinkUrl` in `AppUrlBridge.kt` (additive). App.kt resolves a link to the matching
progress entry — video hint first, then provider hint, then newest session, with a 3 s wait for the
still-loading store — and plays it through the Home row's existing `onContinueWatchingPlay` path,
so no second playback path exists; any miss degrades to opening the title page. The feed policy
builds links through the same shared builder the parser answers.

**Stage 3 — HTTP producer.** **Done (2026-11-30):** a JDK `com.sun.net.httpserver` server (chosen
over a Ktor server stack — one route, no new server dependency) on `127.0.0.1`, default port
`11570` walking up a small fallback range when busy, serving the pinned `/v1/watch-next.json` with
`application/json` and open CORS (spec §1.2), plus the mDNS announcement via `org.jmdns`
(`_watchnext._tcp`, TXT `path=`/`token=0`/`name=`, spec §1.3). Deliberate v1 choice: **loopback,
unauthenticated, no mDNS announcement** — conformant under §1.2 (only wider binds MUST carry the
token), and the Bigscreen consumer's stage-3 rehearsal showed an mDNS announcement for a
loopback-bound server is unreachable (mDNS names resolve to interface addresses, never
`127.0.0.1`). So v1 serves same-machine consumers through the drop directory and URL-configured
consumers through §1.2, and the announcement returns in the same change as the wider bind (which
per §1.2 must carry the §1.4 token and announce `token=1`). Same opt-in gate as stage 1; the file
keeps being written; the server is a superset.

**Stage 4 — spec artifacts + guard tests.** **Done at M0 (2026-11-30, frozen for M1):** the spec
lives at [`docs/watch-next-spec.md`](watch-next-spec.md), the JSON Schema at
[`docs/watch-next/schema-v1.json`](watch-next/schema-v1.json), and the fixture set (sample + six
edge cases) at [`docs/watch-next/examples/`](watch-next/examples/README.md) — published as the
consumer-facing contract before the producer implementation, so the Bigscreen-side reference
consumer builds against fixtures rather than against a runnable Nuvio. Remaining in this stage:
the mutation-verified tests. Tests: schema round-trip and eligibility policy in commonTest
(mutation-verified), deep-link parser cases and atomic file write in desktopTest. No live window
tests; `NavigationActionRatchetTest` untouched.

**Later, deliberately not now:** consuming other services' feeds inside Nuvio's home rows (the
aggregate-row feature — valuable, but it is a consumer and deserves its own design once real feeds
exist to test against), `origin` deep-link enrichment for Plex/Jellyfin, `/sessions.json`
now-playing, mDNS cross-machine auth.

### Roadmap notes from the reference consumer's Waydroid work (2026-11-30)

The Bigscreen shell runs the row in a Waydroid Android TV container on the same machine, which
surfaced three routes for putting a *second* producer's cards (the upstream Android Nuvio app,
`com.nuvio.livetv`) into the same home rows. None change spec v1; they are recorded here because
the decision spans repos. Finalized on the consumer side 2026-11-30 (their
`docs/waydroid-leanback-bridge.md`, commit d89b582, which carries the TvProvider column → spec v1
mapping): route A is the decided generic path, route B the Nuvio fast path, sequenced B first.

- **Route B — the Android app pushes its doc (recorded, not implemented here).** The container can
  reach the host over its NAT gateway, so the Android Nuvio could POST its watch-next doc straight
  to a consumer-side receive endpoint: no root, no package ACL problem, and the consumer needs no
  new fetch logic. It belongs to the **upstream Android app**, not this desktop repo — the
  producer change is "publish to a configured HTTP endpoint", which is a fourth transport
  direction (push) the pull-model spec deliberately does not require; if it ships, it does so as a
  consumer-side convenience over the same schema, dated in spec §7's changelog, not a version
  bump.
- **The zero-privilege pull variant — the Android app serves its doc.** The spec's §1.2 remote-URL
  transport inverted: the app runs a tiny HTTP server on a container port and the host consumer
  fetches `http://<container-ip>:<port>` over the `waydroid0` bridge. Same privilege story as B,
  but the consumer (not the producer) must cope with the container's address changing across
  boots, which is exactly the discovery problem §1.3's mDNS announcement exists for — so a
  container-side announcement would pair with it.
- **Routes A/C (privileged bridge APK, host-side root DB reader)** need `waydroid shell` root or
  per-poll sudo, `adb root` is blocked upstream (Waydroid issue #1015), the container `tv.db` is
  uid-locked host-side, and this Android 16 image's `adb cmd content` binder path is broken. Route
  A — a privileged bridge APK shipped as priv-app via system overlay, reading every app's
  `watch_next_programs`, mapping to spec v1 (provider slug `waydroid`, card ids
  `waydroid:<package>:<id>`), POSTing to the Bigscreen HTTP endpoint over the container→host NAT
  with a launch-relay endpoint for deep links — is now the consumer's decided generic path, owned
  and built on their side; the one-time sudo overlay wizard is theirs too. Unknown fields stay
  non-fatal per spec §4. Nothing is needed from this repo.

## Why this stays mergeable with upstream

New files: the feed module, the writer, the server, the spec artifacts, the tests. Shared edits:
exactly two — the `AppUrlBridge.kt` deep-link variant (additive) and one toggle in the Continue
Watching settings page. `WatchProgressRepository`, `ContinueWatchingSource`, the server providers
and the Home rendering are untouched.
