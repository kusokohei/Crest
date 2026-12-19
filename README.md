# Crest — NSFW CloudStream Extension

Single-provider CloudStream extension project for **Crest** (`com.crest`), fixed to the original website:

- Main site: `https://uncutmaza.cc`
- Search: `https://uncutmaza.cc/?s={query}`

> **Status:** Crest v4.6 (NSFW, extension version 11) — parser, source extraction, diagnostics, security, modern bottom-sheet Settings, reusable/performance-tuned WebView browser, and **manual WebView page import** are implemented and covered by local deterministic unit tests. The live website currently responds to ordinary HTTP requests with `HTTP 403` and `CF-Mitigated: challenge`. Crest reports that accurately and **does not** bypass Cloudflare challenges. A visible browser in Settings lets you complete verification manually and explicitly import the current page for Crest to parse.

## Features

- **Listing/search parsing:** real Uncutmaza cards `.videos-list article.loop-video` (excluding carousel `.bx-clone` clones), with the legacy `a[data-title]` and structural card strategies retained as fallbacks. Thumbnail priority `data-lazy-src` → `data-src` → `src` → `data-main-thumb`, SVG/data placeholder rejection, relative URL resolution, duplicate removal, HD detection (`span.hd-video`), and metadata extraction. Search uses `https://uncutmaza.cc/?s={query}`. Pagination follows `.pagination a[href]` for `/page/{currentPage+1}`.
- **Homepage sections:** seven sections matching the Uncutmaza extension — Latest Videos (`/`), 2026 Hindi Sex Video, Hindi Hot Web Series, Porn Web Series, Hindi Uncut Films, Ullu Originals Web Series, and Niks Indian Porn. Page 2+ appends `/page/N`; `hasNext` comes from the parsed pagination block.
- **Title normalization:** independent helper `CrestTitleNormalizer` removes leading `Download` prefixes and technical quality/encoding tags, normalizes Unicode and separators, removes only technical bracket metadata, and preserves meaningful words, years, and season/episode information.
- **Detail metadata:** `h1.entry-title` (fallback `og:title`), poster `og:image` → `meta[itemprop=thumbnailUrl]` → `video[poster]` in `iframe[srcdoc]`, description `meta[name=description]` → `og:description` → `.entry-content p`, year, ISO-8601 duration, tags, and `.under-video-block` recommendations excluding the current URL. Every detail is a single NSFW video, never a series. Challenge, 404, and challenge-marked HTML is refused by the parser as defense in depth.
- **Video source discovery:** `meta[itemprop=contentUrl]`, `<video src>`, nested `<source src>`, standalone `video source[src]`, FluidPlayer `iframe[srcdoc]` nested HTML and posters, plus an inline `.m3u8/.mp4/.webm/.mkv/.mpd` scanner. Advertising overlays and known ad/placeholder embed hosts are ignored. Duplicate URLs are removed. Direct sources carry referer/origin headers and explicit quality; `<track>` subtitle data is collected when present. Known iframe embeds are resolved through CloudStream extractors; unknown embeds have their HTML fetched (snapshot or ordinary network, no browser cookies) and scanned for direct streams.
- **Networking/security:** same-origin API credential scoping, HTTPS-only Authorized API base URLs, credential stripping on cross-origin redirects, manual redirect loop/limit protection for credentialed requests, coroutine cancellation propagation, and redacted diagnostics.
- **Sanitized diagnostics:** only method, redacted URLs, status, Content-Type, Server, CF-Mitigated, CF-Ray, manual redirect hops, and classification are recorded. Cookies, clearance tokens, authorization values, API keys, and session credentials are never logged or exported.
- **Manual WebView page import:** a visible browser (`CrestWebsiteWebViewDialog`) opens `https://uncutmaza.cc/` for manual Cloudflare verification and normal browsing. Import stays disabled until navigation finishes; pressing **Import Current Page** reads a structured readiness probe (`readyState`, URL, title, rendered HTML, body text, card/detail/video counts) via `evaluateJavascript`, waits up to 8 seconds for rendered content, rejects `about:blank`/empty documents/unsupported pages, and stores a bounded snapshot (canonical URL, HTML, title, card count, timestamp, detected page type) in app-private files. Feedback reports page type, title, card count, HTML size, canonical URL, and import time. No cookies, `cf_clearance`, or authentication tokens are read, exported, or replayed.
- **Automatic listing import:** when enabled (default), the visible browser observes the page with a lightweight, non-serializing readiness probe and imports the canonical root homepage, a registered tag/category section, or a `/page/N` listing page automatically once a stable listing card count (`.videos-list article.loop-video`, legacy `a[data-title]`, or structural cards) is confirmed across two checks. Detail pages (even with recommendation cards), search pages, unregistered paths, non-home hosts, Cloudflare interstitials, empty skeletons, and pages with no cards never qualify. The rendered HTML is read once, validated, and stored as a `CREST3` snapshot with a SHA-256 content hash; unchanged content keeps its existing timestamp and skips CloudStream refresh. After a changed listing snapshot is persisted, Crest refreshes CloudStream's home feed via the host `MainActivity.reloadHomeEvent` when available, otherwise showing "Homepage imported. Return to Crest and refresh Latest Videos." Progress states: Waiting for website, Verification required, Website browsing, Homepage listing detected, Importing homepage, Homepage imported, No video cards detected, Import failed. **Import Current Page** remains available as a manual fallback (saving `?s=` pages as search results and `h1.entry-title` pages as detail snapshots), and the toggle lives in Settings > Website Browser.
- **Settings:** modern dark bottom-sheet UI with rounded cards, status badges, reusable UI helpers (`CrestUi`), and honest connection statuses (`CrestSettingsStatus`). Sections: Website Browser (site status, last import details, Open Website Browser/Refresh), Provider Connection (separate Original HTML, imported snapshot, and Authorized API statuses; Test Connection), collapsible Authorized API (HTTPS validation, password fields with show/hide, Save/Clear), Diagnostics (Technical Details collapsed by default, Test Connection, Copy Diagnostics), Imported Pages (count, last page, type, cards, timestamp, expiry, View Saved Page Summaries, Clear), and Danger Zone (confirmed Clear API configuration, Clear imported pages, Reset Crest settings). The website browser is reused when already open and resumes the last visited page.

## Structure

- `settings.gradle.kts` — Gradle settings and module inclusion.
- `build.gradle.kts` — Shared Android/Kotlin/CloudStream configuration (`AGP 8.7.3`, `Kotlin 2.4.0`, `compileSdk 35`, `minSdk 21`, Jackson pinned to `2.13.1`).
- `Crest/build.gradle.kts` — Plugin metadata (version `11`, NSFW description and TV type, authors, status, language).
- `Crest/src/main/kotlin/com/crest/CrestPlugin.kt` — `@CloudstreamPlugin` entry point registering `CrestProvider` and settings.
- `Crest/src/main/kotlin/com/crest/CrestProvider.kt` — `MainAPI` integration, quality mapping, subtitle emission, extractor integration.
- `Crest/src/main/kotlin/com/crest/CrestParser.kt` — Plain Jsoup parsing, HTML-string entry points (`parseListingHtml`, `parseDetailHtml`, `parseVideoSourcesHtml`), and URL normalization helpers.
- `Crest/src/main/kotlin/com/crest/CrestWebsiteWebViewDialog.kt` — Visible manual-browsing WebView dialog with Back/Reload/Import Current Page/Close controls, exact loading states with elapsed time, `onPageCommitVisible` progressive rendering, on-demand lightweight/full import probes, origin restrictions, and reuse on dismissal.
- `Crest/src/main/kotlin/com/crest/CrestWebsiteWebViewManager.kt` / `CrestBrowserTiming.kt` — Per-Activity reusable WebView lifecycle manager (standard caching, safe destroy-before-create) and separated stage timing with sanitized diagnostics.
- `Crest/src/main/kotlin/com/crest/CrestImportedPages.kt` — Canonical URL validation, import validation, bounded/expiring snapshot store with `CREST3` content hash/deduplication and legacy snapshot compatibility, app-private file storage.
- `Crest/src/main/kotlin/com/crest/CrestHomepageAutoImport.kt` — Pure automatic-homepage detector (two stable lightweight checks), captured-HTML validation, status text, and refresh gating.
- `Crest/src/main/kotlin/com/crest/CrestCloudStreamRefresh.kt` — Safe wrapper around the host `MainActivity.reloadHomeEvent` with graceful fallback when unavailable.
- `Crest/src/main/kotlin/com/crest/CrestTitleNormalizer.kt` — Unicode-aware title cleanup and quality classification.
- `Crest/src/main/kotlin/com/crest/CrestDataSource.kt` — Data-source abstraction, HTML source (with exact-URL imported-snapshot lookup), and clearly unconfigured API source.
- `Crest/src/main/kotlin/com/crest/CrestNetwork.kt` — HTTP transport abstraction, headers, redirect protections, HTTPS-only API validation, cancellation propagation.
- `Crest/src/main/kotlin/com/crest/CrestAccessDiagnostics.kt` — HTTP response classification, redaction, sanitized traffic record.
- `Crest/src/main/kotlin/com/crest/CrestSettings.kt` / `CrestSettingsFragment.kt` / `CrestUi.kt` / `CrestSettingsStatus.kt` — Settings persistence, bottom-sheet UI, reusable view helpers, and pure honest-status model.
- `Crest/src/test/kotlin/com/crest/` — Deterministic JUnit tests using local HTML fixtures.

## Cloudflare access limitation

The live site is protected by Cloudflare and currently returns `HTTP 403` with `CF-Mitigated: challenge` before normal HTML is served. Crest preserves accurate challenge detection and never parses a challenge page as normal listing HTML. It does **not** solve CAPTCHAs/Turnstile, use headless challenge WebViews, extract/replay browser cookies or clearance tokens, spoof fingerprints, or rotate proxies.

**Network failure vs parsing failure:** a network/HTTP failure means Crest did not receive usable HTML (connection error, timeout, 403/challenge, 429, 503, etc.). A parsing failure means HTML was fetched successfully but expected page structure was missing (`AccessStatus.PARSING_ERROR`). Crest distinguishes these in diagnostics.

### Site-owner-side options for original HTML access

To make the original HTML source work again, the website owner can:

1. Allow ordinary read-only HTTPS requests to the public catalogue pages (for example by adjusting Cloudflare WAF/bot rules for read-only paths), or
2. Provide a documented, owner-authorized HTTPS read-only API endpoint and response schema, with credentials limited to that API origin.

Until one of those exists, Crest does not claim the provider works against the live site.

### Manual page import (WebView)

Because Crest's normal HTTP client cannot (and must not try to) bypass Cloudflare, the supported way to use pages you can see in a real browser is:

1. Open **Crest Settings → Website Browser → Open UncutMaza Website**.
2. In the visible browser, complete Cloudflare verification **manually** and browse the site normally.
3. On a listing page (the root homepage, a registered tag/category section, or a `/page/N` page), automatic import (when enabled) detects the stable listing and saves it without another button press; the browser status shows the current stage. For any other page, or when automatic import is off, press **Import Current Page** once the page has finished loading. Crest reads the rendered HTML with `evaluateJavascript`, waits briefly for the page to finish rendering if needed, and saves a snapshot only for that exact canonical URL. Pages that are still loading, empty, unsupported, or Cloudflare interstitials are rejected with a readable message.
4. Return to CloudStream. Crest's existing `CrestParser` parses the imported HTML for:
   - the homepage / section / page listing snapshots (`fetchListing` / `fetchHomepage`),
   - the manually searched results page (`search`, when the canonical `?s=...` URL exactly matches the imported page),
   - detail pages and their video sources/subtitles (`load`, `loadLinks`).

Important behavior and limits:

- **Automatic listing import, manual fallback:** when "Automatically import homepage after it loads" is enabled (default), the visible browser reads the rendered listing page once the card count is stable across two lightweight checks, stores it, and refreshes CloudStream's home feed when the host supports it. Manual import captures `?s=` pages as search results and `h1.entry-title` pages as detail snapshots. Verification/CAPTCHA remains strictly manual: Crest never clicks challenges, reloads automatically, or moves WebView cookies to the HTTP client.
- **Exact URL matching:** a snapshot is used only when its canonical URL equals the requested page. An unrelated snapshot is never substituted. When no snapshot matches and the normal HTTP request fails, the diagnostic explains that no imported snapshot matches and how to import the page.
- **Manual search only:** CloudStream's search box does not drive the WebView. To see search results, manually use the site's search in the browser, then import that `?s=...` results page. CloudStream's `search()` only finds that snapshot when the generated URL matches the imported page; this is not fully automatic CloudStream search.
- **Refresh:** importing a URL again persists fresh HTML with a new timestamp only when the page content changed. Identical content (same SHA-256 hash for an unexpired snapshot) keeps the existing snapshot/timestamp and skips repeated CloudStream home refreshes.
- **Invalid imports never load empty:** a rejected or empty page is never served as a successful empty homepage; CloudStream shows a diagnostic instead. Older invalid snapshots saved by previous versions are discarded on lookup.
- **Policy:** only `https://uncutmaza.cc` (with `www.` folded to the apex) is accepted; snapshots expire after 24 hours; at most 8 snapshots are kept (oldest evicted); a single page is limited to 1,500,000 characters; empty HTML and unfinished Cloudflare verification pages are rejected.
- **No cookie transfer:** WebView cookies/localStorage remain in the normal WebView store for manual browsing, but Crest never reads, exports, logs, or replays them. Direct media requests use ordinary Crest referer headers only.
- **No logging of page HTML:** snapshot contents are stored locally and never written to diagnostics or logs.
- Imported snapshots are used only in Original HTML mode; Authorized API mode remains separate and unconfigured.

### Authorized API mode

API mode stays clearly unconfigured until a real endpoint and schema are supplied. No API paths or JSON fields are invented. Credentials are sent only to the configured HTTPS API origin and are stripped on cross-origin redirects.

## Local prerequisites (Windows)

1. **JDK 17** (set `JAVA_HOME`). Gradle 8.12 cannot parse the Java version string from JDK 27 (`27.0.1.1`); use JDK 17.
2. **Android SDK** with **API 35** installed, and `ANDROID_HOME` set or `local.properties` containing `sdk.dir=...`.

## Local commands (Windows PowerShell)

```powershell
# Run all unit tests
.\gradlew.bat test

# Build debug library outputs
.\gradlew.bat :Crest:assembleDebug

# Build the Crest .cs3 package
.\gradlew.bat :Crest:make

# Build all modules and generate plugins.json
.\gradlew.bat make makePluginsJson
```

Expected outputs:
- `Crest\build\Crest.cs3`
- `build\plugins.json`

## Limitations & attribution

- Built from the official [recloudstream/TestPlugins](https://github.com/recloudstream/TestPlugins) template and conventions observed in [KSHITIJ8473/raghav](https://github.com/KSHITIJ8473/raghav). Phisher98 reference modules were studied for architectural ideas only; no source sections or credentials were copied.
- No TMDB integration was added because no justified, tested use case exists for the currently confirmed page structure.
- The site exposes single playable detail pages; no confirmed episode-list markup exists yet, so entries load as movies rather than fabricating seasons/episodes.
- Imported playback still depends on the media host/extractor accepting ordinary requests from Crest without WebView cookies. If a video host blocks those requests, playback fails at the extractor/player stage; Crest does not bypass host blocks.
- On-device WebView browsing and media playback were not exercised in this headless build environment; the store, validation, parsing, snapshot matching, and no-cookie/referer behavior are covered by deterministic unit tests.
- Do not add secrets, tokens, or credentials to this repository.
