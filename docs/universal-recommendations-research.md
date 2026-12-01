# A universal "Continue Watching / Up Next" feed: how the platforms do it, and what an HTPC could do

Research question: what are the proven, citable ways to build a *simple, universally compatible
content API* that feeds Android-TV-home-style "Continue Watching / Up Next" rows — rows that
recommend titles and, when selected, open that title (a deep link). Companion file to
[stream-source-demotion-research.md](stream-source-demotion-research.md) and
[sports-data-sources.md](sports-data-sources.md); every claim below is linked to the page or source
file that owns it.

## What Nuvio already has

The app is not starting from zero:

- **Row sources.** `ContinueWatchingSource.kt` picks exactly one of LOCAL / TRAKT / SIMKL / MDBLIST /
  YAMTRACK; `WatchProgressRepository` holds resume positions; the server providers already speak
  Plex (`/hubs/continueWatching/items`, `/library/onDeck` — `PlexProvider.kt`) and
  MediaBrowser/Jellyfin (`/Sessions/…` progress reporting — `MediaBrowserProvider.kt`),
  with `ServerResume.kt` reconciling the server's resume point against the local one.
- **Deep links.** `AppUrlBridge.kt` parses `nuvio://meta?type=…&id=…` and `nuvio://party/CODE`.
- **Scheme registration on Linux.** `LinuxAppImageLinks.kt` writes a hidden `.desktop` entry and
  sets the `x-scheme-handler/nuvio` default in the user's `mimeapps.list` — for AppImage installs;
  DEB and Flatpak already register via `MimeType=`.

So the two halves of the question — a row feed, and a scheme that re-opens the right title — both
exist in some form; this research is about the feed's *shape* and which prior art to copy.

## 1. How the platforms do it

### 1.1 Android TV home-screen channels (the TvProvider)

The current mechanism for Android 8.0+ is home-screen *channels*: an app inserts rows into the
system `TvProvider` ContentProvider, and the TV home screen renders them as rows of cards
([Channels on the home screen](https://developer.android.com/training/tv/discovery/recommendations-channel)).
The flow it documents:

1. The app creates a channel of type `TYPE_PREVIEW`, inserts it via `ContentResolver.insert`, and
   requests approval with `ACTION_REQUEST_CHANNEL_BROWSABLE` — the **user must approve** the
   channel in a system dialog. The app's first channel becomes its *default channel* and appears
   immediately; everything after that waits for approval.
2. The app adds *programs* (cards) with a `PreviewProgram.Builder` and
   `INTERNAL_PROVIDER_ID` for its own bookkeeping.
3. When the user selects a card, the home screen **sends the Uri stored in the program's
   `INTENT_URI` attribute** to the app — that intent is the entire deep-link story: "The home
   screen sends the Uri stored in the INTENT_URI attribute of a program to the app when the user
   selects a program. The app should play the selected content."
4. Cards can be updated in place ("update a progress bar showing how much of a program the user has
   watched"), and there is a removal protocol
   (`ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED` / `ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED`)
   the app must honour by deleting the row and never re-inserting it.

The card's field list is the
[video program attribute table](https://developer.android.com/training/tv/discovery/video-programs):
for a movie, the required set is Channel ID, **Intent URI**, **Poster Art URI** (plus aspect
ratio), **Title**, and **DurationMillis**; everything else (genre, content ratings, preview video
URI, release date, `INTERNAL_PROVIDER_ID`) is optional. Practical constraints the same page and the
channels page impose: **no WHERE clauses** on provider queries (they throw security exceptions),
and **all images are cached** — "if you don't change the Uri when you change the image, the old
image will continue to appear."

Library status: the Jetpack artifact is [`androidx.tvprovider:tvprovider` 1.1.0, May 2025](https://developer.android.com/jetpack/androidx/releases/tvprovider)
and is not marked deprecated. The separately-published
[Leanback UI toolkit](https://developer.android.com/jetpack/androidx/releases/leanback) *is* —
"these classes are deprecated. Use Compose for TV instead" — which is the deprecation people mean
when they say "Leanback is deprecated"; it does not touch the `TvProvider` recommendation channel.

### 1.2 The Watch Next ("Play Next") row

The home screen's second row is **system-owned**: "The Watch Next channel is the second row that
appears in the home screen, after the apps row. The system creates and maintains this channel…
your app cannot move, remove, or hide the Watch Next channel's row"
([Add programs to the Watch Next channel](https://developer.android.com/training/tv/discovery/watch-next-add-programs)).
Apps only insert programs into it. On the home screen the row is labelled **Play Next**.

Programs have exactly four types, and the vocabulary is worth copying wholesale — it is the
cleanest published taxonomy of a "what next" card:

| Type | Meaning (quoted from the guide) |
| --- | --- |
| `WATCH_NEXT_TYPE_CONTINUE` | "The user stopped while watching content." |
| `WATCH_NEXT_TYPE_NEXT` | "The next available program in a series the user is watching is available." |
| `WATCH_NEXT_TYPE_NEW` | "New content that clearly follows what the user is watching is now available." |
| `WATCH_NEXT_TYPE_WATCHLIST` | "Inserted by the system or the app when the user saves a program." |

The [required attributes](https://developer.android.com/training/tv/discovery/watch-next-programs)
are Watch Next Type, **Last Engagement Time** ("the time the user or app last engaged with the
program"), and — only for `CONTINUE` — **Last Playback Position** and **Duration**. Selection
behaves like a channel card: the system sends the program's `INTENT_URI`.

The [guidelines page](https://developer.android.com/training/tv/discovery/guidelines-app-developers)
defines eligibility in unusually concrete terms, and is a good checklist for any equivalent feed:

- content is only eligible if **the user interacted with it inside the app**;
- a user "starts a series if they watch more than 2 minutes, or 1 minute after the introduction
  completes" — below that, the episode does not belong in the row;
- never publish more than one episode from the same TV series in the row;
- unfinished items must be published with "a maximum latency of 5 seconds" after the user exits;
- only update the item that changed.

### 1.3 The legacy recommendations row (Android ≤ 7.1)

Before channels, the recommendations row was fed by **notifications**: a background service built
`NotificationCompat.BigPictureStyle` notifications marked with
`Notification.CATEGORY_RECOMMENDATION`, carrying `setPriority` ordering, `setGroup` for co-ranking,
title, description, image, and a `PendingIntent` the launcher fired on selection
([Recommendations in Android N and earlier](https://developer.android.com/training/tv/discovery/recommendations-row),
usable only on API 25 and below). The page's refresh rule is still good advice for any feed
implementation: "don't just remove and repost them, because doing so causes the recommendations to
appear at the end of the recommendations row," and "once a content item, such as a movie, has been
played, remove it from the recommendations." The row itself had **no progress bar** — progress
arrived with the channels/Watch Next design.

### 1.4 Google TV: two paths, both gated

Google's [engagement guidance](https://developer.android.com/training/tv/get-started/google-tv)
describes two integrations for Google TV devices:

- **Client-side Watch Next** — the same `WatchNextProgram` ContentProvider API from §1.2: "you can
  surface that content directly on the Google TV home screen using Watch Next. The user can select
  a tile to deep link directly into playback within your app. Note that a Watch Next integration
  must be certified for quality to show on Google TV devices." Certification is the gate.
- **The Media Actions feed** — the server-side path: "when you provide a JSON media actions feed to
  Google, your content can be discovered through Google TV recommendations and other Google
  surfaces… Google is working with a limited number of providers at a time to integrate them into
  this feature" (same page). The
  [Media Actions documentation](https://developers.google.com/actions/media/) describes the feed as
  "a JSON object containing schema.org entities" that the service **hosts** and Google fetches
  regularly, with each entity carrying its own
  `urlTemplate` deep links; the
  [quality checklist](https://developers.google.com/actions/media/tools/Media_Actions_Quality_Checklists.pdf)
  requires every entity to have a unique `@id`, canonical `url`, and a `urlTemplate` per supported
  platform, with no stale entities. Onboarding is manual: host the feed, complete the checklist,
  contact Google, monitor in Search Console.

The watch-next attributes page notes the two paths meet in the middle: apps using the client-side
API "must populate and align the Internal Provider ID with the internal ID you provide in the Media
Actions feed," so Android TV can reconcile the asset
([Watch Next attributes](https://developer.android.com/training/tv/discovery/watch-next-programs)).
Neither path is open — one needs certification, the other needs Google to accept you as a provider.

### 1.5 Amazon Fire TV

Fire TV has run three generations of this, all gated the same way Google's are — by Amazon's
catalog and launcher integration:

- **Partner Managed Row (PMR)** — apps built recommendation cards with the App Recommendation
  Support Library's `ContentRecommendation.Builder` (content image, background image, intent) and
  pushed them to the Fire TV home screen
  ([Managing Recommendations (Fire TV)](https://developer.amazon.com/docs/fire-tv/pmr-managing-recommendations.html)).
  It is closed: "As of May 2025, Partner Managed Row (PMR) is a limited-access feature and is no
  longer accepting new partner integrations."
- **Content Personalization (the current replacement)** — apps *push watch activity* to Fire TV
  through the [Fire TV Integration SDK](https://developer.amazon.com/docs/fire-tv/get-started-with-firetv-integration-sdk.html)
  and Amazon assembles the rows. The
  [overview](https://developer.amazon.com/docs/fire-tv/introduction-content-personalization.html)
  describes the outcome: "Based on a customer's watch history, the Continue Watching row shows
  in-progress movies and TV shows as well as new episodes of a previously completed series." Gates:
  the customer must **opt in** to sharing viewing information, child-directed apps are excluded,
  and the app "must participate in the catalog integration process, so Fire TV recognizes the
  content IDs" and "must share entitlements for each customer."
- The
  [data type reference](https://developer.amazon.com/docs/vega/0.22/cp-data-type-reference.html)
  shows exactly what a watch-activity event must carry, and again it is a compact, well-chosen
  schema: Content ID (from catalog integration), Internal Profile ID, **Duration** (ms),
  **Current Playback Position** (ms), optional Credits Position ("this field helps Fire TV know
  when a customer has finished watching"), Event Timestamp, and Playback State.

What makes selection open the right app is the
[launcher integration](https://developer.amazon.com/docs/catalog/integrate-with-launcher.html):
the app broadcasts its *capabilities* to the launcher (`com.amazon.device.CAPABILITIES`, package
`com.amazon.tv.launcher`), including either playback or sign-in intent extras
(`PLAY_INTENT_ACTION/PACKAGE/CLASS/FLAGS`, `DATA_EXTRA_NAME` naming the extra that carries the
content ID, and a `PARTNER_ID` Amazon assigned). The launcher then fires that exact intent when the
user selects the title anywhere in Fire TV's
universal browse and search, which is fed by the app's catalog file (EMBER schema; legacy CDF).
Amazon's featured-content deep links are similarly explicit Android intents, encoded by a helper
and testable with `adb shell am start`
([Deep Linking to Featured Content](https://developer.amazon.com/docs/fire-tv/deep-linking-featured-content.html)).

### 1.6 What the card has in common, platform by platform

| | Android TV / Google TV | Fire TV | Stremio (§2.1) | Plex (§2.4) | Jellyfin (§2.3) | Kodi (§2.2) |
| --- | --- | --- | --- | --- | --- | --- |
| Stable identity | `INTERNAL_PROVIDER_ID` (+ Media Actions `@id`) | Content ID from catalog | `id` (+ `idPrefixes`) | `ratingKey` + `Guid` (`imdb://tt…`) | `Id` + `ProviderIds` | `movieid`/`episodeid` |
| Title, artwork | `Title`, `PosterArtUri` | catalog-driven | `name`, `poster` | `title`, `thumb` | `Name`, `ImageTags` | `title`, `art` |
| Progress | `LastPlaybackPositionMillis` + `DurationMillis` | Current Playback Position + Duration (ms) | player events (`currentTime`/`duration` ms) | `viewOffset` / `duration` (ms) | `PlaybackPositionTicks` / `RunTimeTicks` (100 ns) | `resume.position` / `resume.total` (s) |
| Kind of card | `WATCH_NEXT_TYPE_*` | Playback State; row assembled by Amazon | catalog choice | `context: hub.home.onDeck` | filter or endpoint choice | endpoint choice |
| Selection action | `INTENT_URI` replayed | launcher fires stored intent | `stremio://…` link | client follows `key` on its own server | client follows `Id` on its own server | client resumes via its own player |
| Gate | channel approval; certification (Google TV); provider onboarding | catalog + Partner ID + opt-in | none | token | token | local |

The pattern is consistent: **identity, artwork, position/duration, a kind-of-card discriminator,
and a selection action that is a URI the platform replays** — plus an eligibility/registration
story that every walled platform adds and open servers do not.

## 2. Open prior art a Linux HTPC can implement or consume

### 2.1 Stremio's addon protocol and local server

The closest thing to a *published open spec* in this space. The
[addon protocol](https://github.com/Stremio/stremio-addon-sdk/blob/master/docs/protocol.md)
"defines a universal interface to describe multimedia content… typically transported over HTTP…
follows a paradigm similar to REST": one manifest plus one address per resource, where the current
resources are `catalog`, `meta`, `stream`, `subtitles`, `player`, `library`. Requests are
`/{resource}/{type}/{id}.json` (plus an optional `/{extraArgs}` segment, e.g.
`/catalog/movie/top.json?search=…`), CORS must be open on every route, and responses may set
`cacheMaxAge`/`staleRevalidate`/`staleError` for cache control.

The row itself is the
[Meta Preview Object](https://github.com/Stremio/stremio-addon-sdk/blob/master/docs/api/responses/meta.md#meta-preview-object)
— and it is aggressively minimal: `id` ("universal identifier"), `type` (`movie`, `series`, …),
`name`, `poster` (URL, aspect fixed to IMDb-poster or square, size-capped at 100 KB), optional
`posterShape`, `genres`, `imdbRating`, `releaseInfo`. A catalog is
[declared in the manifest](https://github.com/Stremio/stremio-addon-sdk/blob/master/docs/manifest.md#content-catalogs)
(`catalogs: [{type, id, name, extra}]`) and served at `/catalog/{type}/{id}.json`.

Two details matter for a Continue Watching design:

- **Deep links are first-class**:
  [stremio://](https://stremio.github.io/stremio-addon-sdk/deep-links.html) has exactly two
  families — open an addon (`stremio://` + manifest URL) and open a page, the important one being
  `stremio:///detail/{type}/{id}/{videoId}?autoPlay={autoPlay}`, which "attempt[s] playing the
  video… currently only supported in the Android TV app." Deep link support is documented as
  platform-dependent, which is an honest admission the same document should carry about any scheme.
- **Playback progress is already an event protocol**: the
  [`player` resource](https://github.com/Stremio/stremio-addon-sdk/blob/master/docs/protocol.md)
  is push-only — "Stremio sends each event once to every installed addon" — with
  `action=start&currentTime={ms}&duration={ms}` (start/resume), `action=pause…`, `action=stop…`,
  and a rule that "a seek re-sends the current state with the new currentTime." The `library`
  resource carries `libraryAdd`/`watched` events. So Stremio's model is: **apps push progress;
  any catalog endpoint could equally serve the resulting row.**

The desktop app itself runs a local streaming server whose address is a constant:
`DEFAULT_STREAMING_SERVER_URL = 'http://127.0.0.1:11470/'` in
[stremio-web's `CONSTANTS.js`](https://github.com/Stremio/stremio-web/blob/development/src/common/CONSTANTS.js),
with the same server published on 12470 for HTTPS ([server-docker README](https://github.com/Stremio/server-docker/blob/main/README.md)).
That is the local-HTTP-service precedent: one fixed localhost port, plain HTTP, no auth on the
wire (loopback only).

### 2.2 Kodi JSON-RPC

Kodi exposes a JSON-RPC surface over HTTP (default port **8080**, the webserver port
([`services.webserverport` default 8080](https://github.com/xbmc/xbmc/blob/master/system/settings/settings.xml)))
and over TCP (default **9090** — `m_jsonTcpPort = 9090` in
[AdvancedSettings.cpp](https://github.com/xbmc/xbmc/blob/master/xbmc/settings/AdvancedSettings.cpp)).
The [method set](https://github.com/xbmc/xbmc/blob/master/xbmc/interfaces/json-rpc/JSONServiceDescription.cpp)
already contains the row primitives:

- `VideoLibrary.GetRecentlyAddedMovies` / `GetRecentlyAddedEpisodes`;
- `VideoLibrary.GetInProgressTVShows` — implemented as a direct query of the video database's
  "in progress" nav list ([VideoLibrary.cpp](https://github.com/xbmc/xbmc/blob/master/xbmc/interfaces/json-rpc/VideoLibrary.cpp));
- `VideoLibrary.GetEpisodes` / `GetMovieDetails` with `resume` as a requestable property.

The resume shape is `Video.Resume = { position: number, total: number }` in **seconds**
([types.json](https://github.com/xbmc/xbmc/blob/master/xbmc/interfaces/json-rpc/schema/types.json)),
and it is writable from the client: `VideoLibrary.SetMovieDetails`/`SetEpisodeDetails` accept a
`resume` object, `position: 0` clearing the bookmark
(`UpdateResumePoint` in [VideoLibrary.cpp](https://github.com/xbmc/xbmc/blob/master/xbmc/interfaces/json-rpc/VideoLibrary.cpp)).
That makes Kodi's surface not just readable but a two-way resume-sync protocol.

Discovery is published as zeroconf services from the same source:
`PublishService("servers.jsonrpc-http", "_xbmc-jsonrpc-h._tcp", …, webPort, …)` and
`PublishService("servers.jsonrpc-tcp", "_xbmc-jsonrpc._tcp", …, m_jsonTcpPort, …)` in
[NetworkServices.cpp](https://github.com/xbmc/xbmc/blob/master/xbmc/network/NetworkServices.cpp),
plus `_http._tcp` for the web frontend. Authentication is the Kodi webserver's username/password.
Nothing on this surface describes *why* an item is in the row (no CONTINUE/NEXT/NEW distinction
beyond which endpoint you asked), and there is no cross-server deep link — Kodi can only resume
what it serves itself.

### 2.3 Jellyfin

Verified against the [official OpenAPI spec](https://api.jellyfin.org/openapi/jellyfin-openapi-stable.json):

- `GET /Items` accepts `filters=` with the documented option `IsResumable` ("Optional. Specify
  additional filters… Options: IsFolder, IsNotFolder, IsUnplayed, IsPlayed, IsFavorite,
  IsResumable, Likes, Dislikes") — the Continue Watching query.
- `GET /Shows/NextUp` ("Gets a list of next up episodes") with `userId`, `limit`, `fields`,
  `nextUpDateCutoff` — the Up Next query, cuttable by date.
- `GET /Sessions` ("Gets a list of sessions") — the live "now playing" view.
- The item shape (`BaseItemDto`) carries `RunTimeTicks`, `ProviderIds`, `ImageTags`,
  `PremiereDate`, and the per-user `UserData` (`UserItemDataDto`: `PlaybackPositionTicks`,
  `PlayedPercentage`, `LastPlayedDate`, `PlayCount`, `Played`) — progress is 100-ns ticks.

Network discovery is documented: clients broadcast UDP **7359** with `Who is JellyfinServer?` and
get a JSON reply with address, ID and name; 8096/TCP HTTP and 8920/TCP HTTPS; 1900/UDP for DLNA
([Jellyfin networking docs](https://jellyfin.org/docs/general/networking/)). Auth is a token
(`Authorization: MediaBrowser Token="…"`) issued by a login or API-key flow — a real credential,
unlike Stremio's bare loopback. Jellyfin is the most complete *open* implementation of the row:
resume, up-next and now-playing are three separate well-specified queries, and any client that
speaks Jellyfin already renders them.

### 2.4 Plex

The [official PMS API docs](https://developer.plex.tv/pms/) (token auth via `X-Plex-Token`) give
the same three surfaces, plus one extra:

- `GET /hubs/continueWatching` — "Get the continue watching hub" (also reachable as
  `/hubs/continueWatching/items`).
- `GET /library/onDeck` — "Returns recently added, in-progress content across all libraries", with
  hub items carrying `context: "hub.home.onDeck"`, `hubIdentifier: "home.onDeck"`.
- `GET /status/sessions` — "List all current playbacks on this server", each with `User` and
  `Player` objects.
- An explicit *removal* action: the provider feature list includes `continuewatching` ("This
  feature allows the provider to supply an endpoint that will return a hub for merging into a
  global Continue Watching hub") and an action `removeFromContinueWatching`.

The metadata item is rich and instructive: `viewOffset` (current position, ms) alongside
`duration`, `lastViewedAt`, `thumb`/`art`, and external identifiers in a documented format — the
`Guid` array holds `id` "in format 'provider://id' (e.g., `imdb://tt0088763`, `tmdb://105`)"
with internally supported providers imdb/tmdb/tvdb. That provider-prefixed external ID is what
makes a card portable *between* ecosystems, and it is exactly what a universal feed needs.

### 2.5 Trakt (and the tracking services) as a de-facto open feed

Trakt — one of Nuvio's existing row sources — already publishes the data a row needs, as an
authenticated cloud API: `GET /sync/playback` ("Whenever a scrobble is paused, the playback
progress is saved. Use this progress to sync up playback across different media centers or
apps… Each item will have the progress percentage between 0 and 100", with the note "We only save
playback progress for the last 6 months", per the
[legacy API spec](https://trakt.docs.apiary.io/); the current
[docs.trakt.tv](https://docs.trakt.tv) supersedes it). The newer API contract adds
`GET /sync/progress/up_next` — "Retrieves the next episodes to watch for the user" with
`sort_by=recently-aired` ([trakt/trakt-api](https://github.com/trakt/trakt-api)). Scrobble events
("automatically track what a user is watching by sending playback events when a movie or episode
starts, pauses, or stops" — [developer.trakt.tv](https://developer.trakt.tv/docs/getting-started))
are the write path. So "use an existing tracking service as the transport" is already one of
Nuvio's row sources; what it cannot do is carry *another service's* deep link (a Trakt card has no
Plex/Jellyfin destination), which is the gap this research is about.

### 2.6 The Linux desktop side: what exists, and what doesn't

- **Scheme registration** is standardised: a `.desktop` file declares `MimeType=x-scheme-handler/…`
  and `Exec=… %u` (field codes `%u`/`%U` in the
  [desktop entry spec](https://specifications.freedesktop.org/desktop-entry-spec/latest/)), and the
  default handler lives in `mimeapps.list` under `[Default Applications]`
  ([mime-apps spec](https://specifications.freedesktop.org/mime-apps-spec/latest/)). GIO's
  documentation is explicit that URI schemes ride the MIME machinery: GIO "uses… the MIME handler
  mechanism, together with `x-scheme-handler` pseudo-MIME-types"
  ([GIO overview](https://docs.gtk.org/gio/overview.html)). `LinuxAppImageLinks.kt` already does
  exactly this for `nuvio://`.
- **MPRIS** is the other D-Bus surface: "a standard D-Bus interface which aims to provide a common
  programmatic API for controlling media players… discovery, querying and basic playback control of
  compliant media players, as well as a tracklist interface"
  ([MPRIS spec](https://specifications.freedesktop.org/mpris-spec/latest/)). It describes *what is
  playing now* and lets a launcher/remote control it — useful adjacency for an HTPC, but it is a
  "current track" interface, not a recommendation feed, and it has no notion of resume points for
  titles that are not playing.
- **There is no freedesktop "recommendations" or "continue watching" spec.** Nothing in the
  [specifications index](https://specifications.freedesktop.org/) defines a cross-app "what should
  this user watch next" feed; the closest analogues in spirit are the notifications and shell
  surfaces, neither of which carries progress or a per-title resume. The desktop does give the
  *launch* half (scheme handlers) but not the *row* half. Any universal row on Linux is therefore a
  new agreement, not a spec to adopt.

## 3. Candidate designs for a simple universal API

Three of these are things Nuvio could *produce*; the fourth is a mode of the existing design.

### A. Localhost HTTP+JSON feed with deep-link URIs (the Stremio-server model)

A small HTTP service on a fixed loopback port (Nuvio already runs one for streaming) that answers
`GET /continue-watching.json` (and `/up-next.json`) with a flat list of cards (schema in §4).
Each card carries a stable id, provider, artwork, position/duration, and one or more
**deep-link URIs**: the originating service's own link where one exists (e.g. a Jellyfin item URL
or `plex://` id), and `nuvio://meta?type=…&id=…` as the launchable fallback. Registration for
`nuvio://` already exists on Linux (`LinuxAppImageLinks.kt`).

- **Precedent:** Stremio's server (fixed `127.0.0.1:11470`), Kodi's JSON-RPC (8080/9090),
  Jellyfin (8096) — the localhost HTTP service is the standard Linux media-server shape.
- **Auth:** loopback is a real boundary but not sufficient for anything that can also serve
  progress (write path). A random per-install bearer token written to a file under
  `~/.config/nuvio/` is the middle ground Kodi and Jellyfin both approximate, and keeps the read
  path curl-able.
- **Cross-machine:** optional. mDNS publication is a solved, citable pattern — Kodi publishes
  `_xbmc-jsonrpc-h._tcp`/`_xbmc-jsonrpc._tcp` from `NetworkServices.cpp`; Jellyfin uses a
  broadcast on UDP 7359 — and a card feed is strictly less sensitive than a JSON-RPC library, but
  every remote consumer then needs the token, which is where the design stops being "simple".
- **What it reuses:** the existing local server, the existing deep-link parse (`AppUrlBridge.kt`),
  the existing provider aggregates (ContinueWatchingSource + server providers + Trakt/Simkl).
- **Cost:** a server process must run (or be spawned on demand), and every consumer needs bespoke
  glue. No other frontend will know about the port by accident.

### B. Implement an existing open server API verbatim (Jellyfin-compatible subset)

Publish a *real* (small) Jellyfin-compatible surface: `/Users/{id}/Items?Filters=IsResumable`,
`/Shows/NextUp`, `/Sessions`, a login that issues a token. Any existing Jellyfin client (mobile,
TV, web, kodi-joins) could then point at the HTPC and get a correct Continue Watching/Up Next row
without knowing about Nuvio.

- **Precedent:** Jellyfin's spec is public and stable ([api.jellyfin.org](https://api.jellyfin.org));
  Nuvio already speaks the client side of it, so the DTO vocabulary is in the codebase.
- **Cost/benefit asymmetry:** the *consume* side is free, but the *produce* side means impersonating
  a server: version handshake, auth handshake, image endpoints, tick units (100 ns — Plex is ms,
  Kodi is s; Nuvio is ms), and behaviour contracts well beyond three endpoints. It buys the most
  compatibility for the least *external* design work, but it is the largest code surface of the
  four and couples Nuvio to Jellyfin's schema evolution. It also answers a question (existing
  Jellyfin clients) that a HTPC row feed does not really have.
- A lighter variant: **speak only the row, in Jellyfin's vocabulary** (the three endpoints above,
  token auth, tick fields), documented as "Jellyfin-shaped, not Jellyfin". Honest, but the
  compatibility claim weakens to "if the client tolerates a partial server."

### C. Well-known static JSON file (the "documents over the wall" model)

No server: Nuvio writes `~/.local/share/nuvio/continue-watching.json` (and possibly announces the
path itself over a single fixed port or mDNS TXT record that just carries a path). Any frontend on
the machine — or any process able to read the home directory — renders the row directly.

- **Precedent:** Google's Media Actions feed is a hosted JSON file fetched on a schedule
  ([developers.google.com/actions/media](https://developers.google.com/actions/media/)) — the
  static-file model is what the largest provider in the space actually uses, at internet scale;
  Amazon's Fire TV catalog (EMBER) is likewise a file pushed to Amazon. A well-known local file is
  the same idea with the network removed.
- **Auth:** file permissions. Discovery: the file's location is the convention (or a
  `XDG_CONFIG_HOME`-relative path documented in this repo).
- **Freshest-data problem:** progress changes constantly, so either the writer publishes on change
  (cheap — a few KB JSON) or readers need "file mtime" polling. No push channel; consumers get
  latency. There is also no place for the *live* "now playing" half (Jellyfin `/Sessions`,
  Plex `/status/sessions`), which a server (A or B) provides naturally.
- **What it reuses:** everything A reuses minus the server; adds one `writeAtomic`-style publish
  step. Lowest total code, but every consumer still needs bespoke glue, and two writers
  (Nuvio + another app) on one machine have no arbitration story.

### D. Publish through an existing tracking service (Trakt as the transport)

No new API at all: keep using Trakt (or Simkl) as the single upstream; other frontends integrate
those services as Nuvio does today. This is the design *Nuvio already has*, one source at a time
(`ContinueWatchingSource.kt`).

- **Precedent:** Trakt's `/sync/playback` and `/sync/progress/up_next` are open, documented,
  cross-media-center by design ("sync up playback across different media centers or apps").
- **What it cannot carry:** another service's destination. A Trakt card identifies a title
  (`imdb://`, `tmdb://`, `tvdb://` ids) but contains no Plex/Jellyfin/Stremio deep link — each
  frontend must re-resolve. It also requires a cloud account, an OAuth app and network access for
  something a desktop row could serve locally (§2.5), and Stremio's player events show progress can
  ride a local protocol just as well (§2.1).
- It remains the right **write path** for option A/C: Nuvio scrobbles to Trakt as it does now,
  while the row feed serves the local aggregate.

### Loopback auth and discovery, concretely

For any local server design (A), the working configuration the evidence supports is:

- **Bind to `127.0.0.1` only** by default (Stremio, Kodi and Jellyfin all expose configurable
  addresses; the safe default is loopback).
- **Token**: a random string generated at first start, persisted next to the app config, required
  on every request; the file-based design (C) sidesteps this with file permissions.
- **Cross-machine** only behind an explicit opt-in, with mDNS publishing (Kodi's service names or
  Jellyfin's UDP discovery are the two proven patterns) *and* the token — the combination Jellyfin
  itself requires for any remote use.

## 4. The minimal card schema

Taking the intersection of the platforms in §1.6 — each field exists in at least two published
schemes:

| Field | Why | Evidence |
| --- | --- | --- |
| `id` (stable, namespaced) | update-in-place and dedup | Android `INTERNAL_PROVIDER_ID` (change it and the row breaks reconciliation); Stremio `id`; Plex `ratingKey` |
| `kind` | row semantics | Android's `WATCH_NEXT_TYPE_CONTINUE/NEXT/NEW/WATCHLIST` is the only published taxonomy; map from Plex hub context, Jellyfin endpoint, Kodi endpoint |
| `type` + `ids` (provider-prefixed external ids) | identity that survives ecosystem changes; matching | Plex `Guid` `imdb://tt…`, `tmdb://105`; Jellyfin `ProviderIds`; Stremio `idPrefixes` |
| `title`, `artwork` (with shape/aspect) | rendering | Android `Title`+`PosterArtUri`+aspect; Stremio `poster`+`posterShape`; Plex `thumb` |
| `positionMs`, `durationMs` | resume and progress bar | Android `LastPlaybackPositionMillis`/`DurationMillis`; Fire TV Current Playback Position/Duration (ms); Plex `viewOffset`/`duration` (ms); Jellyfin ticks; Kodi seconds — **ms is the majority** |
| `lastEngagementAtMs` | row order | Android `LastEngagementTimeUtcMillis`; Plex `lastViewedAt`; Jellyfin `LastPlayedDate` |
| `deepLink` (one or more URIs) | the entire "open that service's content" half | Android `INTENT_URI`; Fire TV launcher intents; Stremio `stremio://…`; (missing everywhere — this is the field a universal feed adds) |
| `expiryMs` or availability end | pruning | Fire TV watch activity Event Timestamp; Stremio `cacheMaxAge`; Google Media Actions' "no stale entities" rule |
| `series`/`episode` linkage (optional) | Up Next correctness | Android guidelines: one episode per series, NEXT only after the user started the series |

The one field no platform shares is `deepLink` — each closed platform replays an intent it was
handed by the app itself, and each open server makes clients construct URLs against its own
address. A universal feed's core contribution is carrying that URI in the card, which is exactly
what `nuvio://meta?type=…&id=…` already is; the open question is only whether the feed should also
carry the *originating service's* native link (Plex `plex://`/`watch.plex.tv` slugs, Jellyfin item
URLs) so a non-Nuvio frontend can hand the title to the right service itself.

## 5. Comparison

| | A. Localhost HTTP feed | B. Jellyfin-compatible subset | C. Static well-known file | D. Trakt as transport |
| --- | --- | --- | --- | --- |
| Complexity to produce | low–medium (server + token + publish loop) | high (auth, ticks, image routes, handshake) | lowest (one file write) | none (already exists) |
| Compatibility for outside frontends | needs bespoke glue | **best** (existing Jellyfin clients) | needs bespoke glue | **best today** (everyone integrates Trakt) |
| Carries deep links / "open that service" | yes — its own contribution | no (clients construct URLs) | yes | no (ids only, re-resolve per frontend) |
| Live "now playing" (sessions) | natural | natural | no | no |
| Push/latency | server push or polling | server push or polling | file mtime polling | cloud polling |
| Auth | loopback + token | Jellyfin token flow | file permissions | cloud OAuth |
| Cross-machine | optional (mDNS + token) | in scope by construction | same machine only | everywhere (cloud) |
| What Nuvio reuses | local server, provider aggregates, `nuvio://` scheme + `AppUrlBridge`, Trakt write path | `MediaBrowserProvider`'s DTO/client vocabulary, provider aggregates | provider aggregates, scheme registration | `ContinueWatchingSource`/Trakt integration as-is |
| Future upstream-merge risk | isolated new files | touches/shares schema vocabulary with existing providers | isolated new files | none |

## 6. What the evidence points to

The consistent shape across everything citable: **one small JSON surface that exposes resume
(Cards with position/duration/lastEngagement) and next-up, carrying provider-prefixed external ids
and a deep-link URI, with the eligibility rules Android publishes (2-minute rule, one episode per
series, immediate publish on exit) as the content policy.** Options A and C are cheap and isolated;
A is the design with a working precedent in every major Linux media stack (Stremio server, Kodi
JSON-RPC, Jellyfin) and the only one that can also answer "what is playing right now"; C is the
zero-server fallback; D is what already ships and remains the write path for either; B buys
compatibility with existing clients but at a cost and coupling level the HTPC row itself does not
require. Nothing on the Linux desktop standardises the row today, so the desktop half of the work
is only the scheme handler — which `LinuxAppImageLinks.kt` already implements.
