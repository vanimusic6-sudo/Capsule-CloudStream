# Capsule Online for CloudStream (Beta 0.3)

Independent Kotlin extension, migrated from the successful build of Capsule Online 0.2. No private Cinema history, third-party Lampa/Skaz code, tokens or credentials are included.

## Install
Add this repository URL in CloudStream → Settings → Extensions → Add repository:

https://raw.githubusercontent.com/vanimusic6-sudo/Capsule-CloudStream/main/repo.json

Development builds are compiled and validated but not automatically published. The existing published beta stays available until a manually approved completed release. Beta targets the pinned CloudStream pre-release SDK; stable client compatibility and actual device playback are not established. No public package should be listed before CI passes.

## Content and settings
Built-in sample: Big Buck Bunny (© 2008 Blender Foundation, CC BY 3.0; https://peach.blender.org/about/).

Add up to three authorized HTTPS JSON catalogs and separate Bearer tokens issued by their operators. Test connectivity before saving. Remote catalogs are merged by TMDB ID and media type, duplicate episodes merged, and unavailable feeds isolated. Existing bookmarks using pre-merge remote IDs may need refreshing. For TMDB metadata, enter your personal TMDB API Read Access Token. Tokens are encrypted with Android Keystore and bound to their catalog endpoint. No tokens are embedded in the extension. Search also matches localized TMDB titles when a token is configured, but returns only items in the imported catalog; it is not a full TMDB browsing service.

Catalog: JSON array with id, title, optional tmdbId, year, plot, poster, videos and episodes. Videos contain url, quality (height), voice. Episodes contain season, episode, title, videos. Optional cub object contains plot/poster exported with permission; no live CUB integration.

Capsule VOD is an independent client for the documented Lampac JSON API (https://github.com/lampame/LampaC/blob/main/Lampac/docs/api/online.mdx). Enter your authorized HTTPS Lampac origin and user token, and your TMDB token. It browses TMDB films and series, enumerates episodes, discovers enabled sources, handles JSON season/voice/play responses, and exposes supported direct streams to CloudStream. No credentials in source. Skaz-specific VOD login is not implemented and its compatibility has not been established. RCH challenges, proprietary JS, and protected/header-dependent streams are intentionally not executed. No live Lampac account has been used to verify playback. IPTV has been removed. Native playback/downloads/casting are delegated to CloudStream, not tested on-device. HTTPS exact hostname validation is not a network sandbox: player redirects, nested playlist URLs and DNS are outside this extension's enforcement. Use trusted catalog operators. Full dependency/security audit and TMDB logo attribution remain pending before stable release. No project license selected by owner yet; public source does not itself grant reuse rights.

This product uses the TMDB API but is not endorsed or certified by TMDB.

The VOD settings include a diagnostic for TMDB and the authorized Lampac API. API reachability is not proof of entitlement or successful video playback. Unsupported streams remain excluded. The published plugin must not be treated as completed Skaz integration.

## 0.7 catalog fix
The primary provider is now Capsule Online (TMDB browsing); personal catalogs are under Capsule Library. Existing provider-specific bookmarks may need reselection. Browsing, search and details no longer depend on a configured VOD server. Both user-owned v3 API keys and v4 read tokens are supported. The separate TMDB check tests an actual popular catalog request. No TMDB credentials are distributed, and network restrictions are not bypassed. Successful metadata is cached in memory briefly. Skaz account binding remains unsupported; browser sign-in alone does not transfer a session.

## Development: host TMDB metadata
Catalog browsing defaults to the installed CloudStream TmdbProvider (public host API; no copied API credentials). A user-supplied key enables localized catalog requests; if that path fails, use the host metadata implementation, which may return English. The built-in provider is present in CloudStream v4.9.1 source; compilation alone does not establish runtime compatibility. Skaz VOD binding remains unimplemented. Do not publish as a completed release until live account, catalog and playback smoke tests pass.

## Skaz client review
The user-supplied client shows that account context is read from existing Lampa storage, not created by the VOD plugin. The denial handler exposes server-provided account/payment links. The source does not establish an independently supported login/session-exchange API. Capsule now recognizes structured access denials from configured authorized VOD servers, preserves only a short-lived validated HTTPS browser-action link, and never renders remote HTML or executes remote commands. It does not treat browser login as a completed CloudStream binding. No upstream client code was copied or redistributed; no remote bridge/eval implementation was added. Do not claim Skaz login or playback works without an approved integration and a real account smoke test.

## 0.9 keyless catalog development
Optional TMDB key / host TMDB, then independent Wikidata film metadata (CC0; https://www.wikidata.org/wiki/Help:Data_access) and TVmaze series metadata (CC BY-SA; https://www.tvmaze.com/api). TVmaze summaries are not copied; attribution is displayed with each record, and image URLs are restricted to static.tvmaze.com (image rights may differ). Wikidata home uses a small curated set of films, not a live popularity ranking; search is dynamic. TVmaze is English-first; Russian search and coverage can be incomplete. A unique external ID is needed to connect alternative metadata to an authorized VOD server; neither metadata source provides licensed streams. Open films are independently playable from official Blender download links with credits. API contract smoke checks are separate from compilation; Android runtime playback is not verified. Skaz account binding remains unavailable. No new library dependencies or third-party API keys are bundled.

## 0.10 catalog and VOD development
17 home sections including 6 film genres and 6 TV genres, with optional TMDB and public metadata fallback. Wikidata searches use paged entity IDs; genre rows are not popularity charts. TVmaze rows retain all filtered entries from each index page and ratings are page-local. A top-rated movie row is omitted if its genuine ranking source is unavailable. Wikimedia Commons poster lookup accepts only explicit public-domain/CC0 raster images and preserves source attribution; unknown licensing means no image. Exact Wikidata sitelinks provide Wikipedia extracts with article and CC BY-SA attribution. Metadata fallback for previously selected TMDB IDs uses exact identifiers, not guessed titles. VOD recognizes same-origin JSON call/link actions and emits resolved authorized links per batch. No RCH, remote JS, credential impersonation or Skaz session exchange implemented. Live playback and account binding remain unverified. New release not automatically published.

Search merges native/TMDB and public catalog results, retaining distinct release years and media types; protected provider denials remain visible when every stream fails. The VOD diagnostic checks source discovery, not just search capability; it does not establish a Skaz session or assert video entitlement.

## Playback foundation
Exact TMDB ID + media type + season/episode joins authorized personal catalogs directly to the main catalog, without a TMDB request at playback time. A VOD lookup cannot suppress an already returned catalog stream. Missing metadata falls back to exact identifier lookup and then an ID-only VOD query. No Skaz credentials are guessed, extracted from another application, or replayed. The public Skaz subscription account page is not a documented third-party VOD session API; account exchange and live Skaz streams remain unverified. Wikipedia resolves redirects and its live test targets a non-disambiguation article. No automatic publication of this development build.

## 0.11 first-launch catalog
A build-time public metadata snapshot provides independently validated shelves without any API call on first launch. Snapshot films use Wikidata CC0; TVmaze metadata uses CC BY-SA with record attribution on details; image rights may differ. This is a snapshot, not a live popularity chart. CI requires at least 12 nonempty shelves before producing a package. Subsequent pages and title details require network. Capsule Library is no longer registered as a second provider; its entries and playback are exposed inside Capsule Online. Old provider-specific bookmarks may require reselection. No Skaz third-party authentication contract has been established; no claims of working Skaz login or streams. The generated source is stored in the build directory and is not checked into git. No new library dependencies.

The first-page snapshot does not wait for unavailable optional shelves. The VOD diagnostic is independent of TMDB input. The user must supply an authorized server address and its own service-issued token; no Skaz credential exchange is implemented. The movie ranking shelf is not fabricated when a ranking feed is missing.
