# Development Notes — Crest

## Version history

### v4.3 — Modern bottom-sheet Settings redesign (extension version 6)
- `CrestSettingsFragment.kt`: replaced the AlertDialog settings screen with a programmatic Material `BottomSheetDialogFragment` (Material added as `compileOnly`, supplied by the CloudStream host and not bundled into the `.cs3`). Dark charcoal sheet with rounded top corners, drag handle, scrollable content, max 520dp width on tablets, 92% screen height, keyboard resize handling, and Android TV focus rings. Sections: header (CREST / Settings / subtitle / version / close), Website Browser, Provider Connection, Authorized API (collapsible), Diagnostics, Imported Pages, and Danger Zone.
- `CrestUi.kt`: reusable programmatic widgets and builders — design tokens, rounded cards, section labels, status pills, status rows, info rows, action rows, primary/secondary/danger buttons, password-capable text input cards with HTTPS/error hints and show/hide toggle, expandable cards with animated chevron, code panel, confirmation dialogs, and focus/ripple drawables.
- `CrestSettingsStatus.kt`: pure honest-status model. HTML source shows Connected only after a successful normal HTTP test; a Cloudflare challenge shows "Verification required" plus the exact required message; blocked requests show "HTTP blocked"; imported snapshots show "Imported snapshot available" or "Not configured"; API configuration shows "Configured" (amber) or "Not configured" and never "Connected" because endpoint schema is unimplemented; browser readiness is separate. Also formats snapshot expiry, sanitized snapshot technical details, and saved-page summary lines (never HTML).
- `CrestSettings.kt`: persists the last connection `AccessStatus` classification; added `clearCredentials()` (clears only API URL/key/token) so API clear and full reset are distinct.
- `CrestWebsiteWebViewDialog.kt`: remembers the last allowed visited page for reopening (avoids unnecessary homepage reloads), exposes `attachCallbacks`/`onDialogDismissed`, and is reused when already open (no second browser instance). The existing WebView security model, import probe, origin restrictions, and no-cookie-transfer policy are unchanged.
- Added `CrestSettingsStatusTest.kt` (9 tests) covering honest status badges/summaries, exact Cloudflare message, error sanitization/redaction, expiry labels, snapshot details without HTML/secrets, and separate credential clear vs. full reset.
- All destructive actions (clear API configuration, clear imported pages, reset settings) require confirmation describing their exact effect; browser cookies/storage are never cleared.

### v4.2 — Reliable WebView imports (extension version bumped to 5 in the follow-up commit)
- **Root cause of empty homepage imports:** the Import button could be pressed before the WebView finished loading, the JS callback returned raw HTML with no readiness/content check, and the store accepted any complete-looking document — including the 39-character `<html><head></head><body></body></html>` skeleton — which was then served as a successful empty listing.
- `CrestWebsiteWebViewDialog.kt`: tracks navigation start/finish/error and loading progress, disables Import until navigation completes, polls a structured probe (`url`, `title`, `readyState`, `document.documentElement.outerHTML`, body text length/sample, `a[data-title]` count, `h1.entry-title` presence, video count) every 400 ms for up to 8 s after navigation, rejects `about:blank`/non-UncutMaza origins, and never imports the initial empty document. On timeout it shows `The page has not finished rendering. Wait for the website to load, then try importing again.` Success feedback reports page type, title, card count, HTML chars, canonical URL, and import time.
- `CrestJavascriptResult.decodeProbe` decodes the structured probe JSON exactly once (rejecting string literals, double-encoded payloads, and non-string `html`), so JSON-encoded strings are never stored as HTML.
- `CrestImportedPages.kt`: `CREST2` snapshot header stores title/card count; import validation rejects empty bodies, the 39-char skeleton, incomplete loading states, strong Cloudflare interstitials, unsupported pages, and no-results searches with understandable messages; legacy invalid snapshots are discarded on lookup/list/prune. Root URLs canonicalize to `https://uncutmaza.cc/`; search URLs require `?s=` and preserve query encoding.
- `CrestDataSource.kt` / `CrestProvider.kt`: matching root snapshots are parsed into listing cards; empty parsed listing/search results become `PARSING_ERROR` diagnostics, never a successful empty homepage; diagnostics include snapshot title and card count.
- `CrestSettingsFragment.kt`: last imported page now shows title and video card count.
- Added `CrestImportV42Test.kt` (12 tests) covering skeleton/incomplete/unsupported/no-results rejection, structured probe decoding, readiness/waiting states, root normalization, homepage snapshot matching without network, listing normalization/dedupe, exact search matching/encoding, detail import, and defense-in-depth against empty homepage responses.

### v4.1 — Manual WebView page import (version kept at 4)
- Added `CrestWebsiteWebViewDialog.kt`: visible WebView browser at fixed initial URL `https://uncutmaza.cc/`; JavaScript and DOM storage enabled for normal manual browsing; loading indicator, page title, URL label, Back, Reload, **Import Current Page**, and Close controls; safe WebView cleanup on dismiss/destroy; navigation restricted to the UncutMaza HTTPS site with unsafe schemes rejected; SSL errors cancelled. It never reads or exports cookies, never touches `cf_clearance`, and never automates CAPTCHA/verification interaction.
- Added `CrestJavascriptResult.decodeString` for decoding the JSON string returned by `WebView.evaluateJavascript` when reading `document.documentElement.outerHTML` on explicit user action.
- Added `CrestImportedPages.kt`:
  - `ImportedPagesStore` with injectable `ImportedPageStorage` and clock for deterministic tests.
  - Canonical HTTPS-only URL validation for `uncutmaza.cc` (`www.` folded to apex, default port only, no user-info/fragment/control chars).
  - Import validation: rejects non-HTML, empty, oversized (>1,500,000 chars), invalid-origin, and unfinished Cloudflare verification pages; detects page type (`LISTING`, `SEARCH`, `DETAIL`, or null).
  - Bounded store: max 8 snapshots (oldest evicted), 24-hour expiration, exact-URL lookup, refresh-by-reimport. Stores canonical URL, HTML, timestamp, page type in app-private files under `filesDir/crest_imported_pages`. No cookies or tokens.
  - `CrestImportedPages` process-wide access point initialized in `CrestPlugin.load`.
- `CrestParser.kt`: added `parseListingHtml`, `parseDetailHtml`, `parseVideoSourcesHtml` entry points that parse already-obtained HTML without a network request, reusing the existing parsing/selector/normalization/dedup logic. Refined `looksLikeChallengePage` to strong interstitial markers only (title markers, `__cf_chl_`, `cf-browser-verification`, "enable javascript and cookies to continue") so a normal rendered page containing Cloudflare's `challenge-platform` detection script is not falsely rejected; the HTTP classifier still uses the full marker set plus headers.
- `CrestDataSource.kt`: `HtmlCrestDataSource` now checks an injected snapshot provider for an exact canonical-URL match before making an HTTP request; homepage, search, detail, and video-source retrieval all reuse parsed snapshot HTML. When no snapshot matches, normal network behavior and diagnostics are preserved and a clear hint about importing the page is appended to failure details. Snapshots are never substituted across URLs.
- `CrestProvider.kt`: accepts an `importedSnapshotProvider` and passes it through `CrestDataSourceSelector` to the HTML data source (defaults to `CrestImportedPages.find`).
- `CrestSettingsFragment.kt`: added **WEBSITE BROWSER** section with Open UncutMaza Website, last imported page/type/timestamp, and Clear Imported Pages (with confirmation); existing Connection, Actions, Technical Details, and Authorized API sections preserved.
- Added `CrestImportedPagesTest.kt` (15 tests) covering origin/URL canonicalization, JS result decoding, import validation (empty/non-HTML/challenge), listing/search/detail import and page-type detection, exact URL matching, non-substitution, expiration, storage limits/eviction/oversize rejection, refresh, clear, snapshot-based data source access without network calls, missing-import diagnostics, imported snapshot parsing failure, referer/no-cookie behavior, selector wiring, and the global store.

### v4 — Parser, source extraction, security, and Settings upgrade
- Added `CrestTitleNormalizer.kt`: independent Unicode-normalizing title cleanup, `Download` prefix removal, technical quality/encoding stripping, technical-only bracket removal, year preservation, season/episode extraction, and explicit resolution classification (`VideoQuality`).
- `CrestParser.kt`:
  - Listing titles are normalized; season/episode/year/quality metadata is preserved.
  - Challenge HTML is conservatively refused before listing/detail/source parsing.
  - Detail metadata uses confirmed selectors and year extraction from the normalized title.
  - Video sources collect explicit quality, referer, MIME type, and real `<track>` subtitles; ad overlays are excluded; duplicate URLs are removed.
- `CrestProvider.kt`: maps source quality, emits subtitle files when present, preserves direct-source referer/headers, and lets CloudStream extractors resolve iframe embeds while preserving their returned metadata.
- `CrestDataSource.kt`: missing detail metadata is classified as `PARSING_ERROR` (HTML fetched, parsing failed), distinct from network/challenge failures.
- `CrestNetwork.kt`: Authorized API base URLs must be valid HTTPS URLs without embedded user-info; credentials are never attached to non-HTTPS origins; `CancellationException` now propagates.
- `CrestSettings.kt`: rejects non-HTTPS/malformed API base URLs on save.
- `CrestSettingsFragment.kt`: reorganized into Connection, Actions, and Authorized API sections; added challenge explanation, collapsed Technical Details, Copy Diagnostics, password-style fields, HTTPS hint, and confirmation before clearing settings.
- Tests expanded with deterministic local HTML fixtures covering title normalization, year/season preservation, lazy thumbnails, SVG rejection, relative URLs, detail metadata, source quality/subtitles, duplicate removal, ad exclusion, challenge refusal, HTTPS-only API validation, credential isolation, cancellation propagation, redaction, and settings persistence.

### Earlier versions
- **v1:** Project scaffold, Gradle wrapper `8.12`, CI publishing to `builds` branch, initial parser tests.
- **v2:** Networking/diagnostics/settings foundation and HTML data source.
- **v3:** API credential origin scoping, source selector, safe redirects, sanitized traffic diagnostics, v4 version bump commit history.

## Security & architecture limitations
- **No anti-bot bypass:** Crest does not solve CAPTCHAs/Turnstile, harvest/replay Cloudflare clearance cookies, spoof fingerprints, use headless challenge solvers, or rotate proxies. The visible WebView is for manual browsing by the user; HTML is exported only when the user presses Import Current Page, and WebView cookies are never transferred to `CrestNetwork` or media requests.
- **Manual navigation required:** CloudStream search and browse do not drive the WebView. Homepage, search-results, and detail pages must be imported manually at the exact canonical URL; search only resolves an already-imported `?s=...` page.
- **Live access:** `https://uncutmaza.cc` currently returns `HTTP 403` with `CF-Mitigated: challenge` to ordinary requests. Diagnostics report this; live provider browsing remains blocked until the site owner allows read-only requests or provides an authorized API.
- **Settings storage:** standard Android app-private `SharedPreferences` (`MODE_PRIVATE`) is sandboxed but not hardware-encrypted by the plugin.
- **Authorized JSON API:** data source intentionally unconfigured until documented endpoint paths and JSON schema are supplied. No endpoints or fields are invented.
- **Series/episode data:** no confirmed episode-list markup is currently documented, so Crest does not fabricate episodes; detail pages load as single movie-style entries with preserved season markers where present.
- **Local build environment:** Gradle 8.12 fails with Java `27.0.1.1` version parsing; use JDK 17 (`JAVA_HOME`) and Android SDK API 35 (`ANDROID_HOME`).

## Verification
- Run `.\gradlew.bat test`, `.\gradlew.bat :Crest:assembleDebug`, `.\gradlew.bat :Crest:make`, and `.\gradlew.bat make makePluginsJson` with JDK 17 and Android SDK API 35.
- Do not commit or push until changes are reviewed; CI will publish `Crest.cs3` and `plugins.json` to the `builds` branch on push to `main`.
