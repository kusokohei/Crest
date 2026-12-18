# Development Notes — Crest

## Completed
- **Phase 1 — Reference inspection:** Inspected `KSHITIJ8473/raghav` (`master`) and `recloudstream/TestPlugins` (`master`), compared AGP/Kotlin/CloudStream/Jackson versions, and checked the local Windows environment.
- **Phase 2 — Project scaffold & CI:** Created the single-provider `Crest` project in `c:\crest`, official Gradle `8.12` wrapper, `repo.json`, and GitHub Actions workflow (`.github/workflows/build.yml`) publishing safely to the `builds` branch (no force-push).
- **Phase 3 — Verified HTML parser:** Implemented `CrestParser.kt` (unchanged by the networking upgrade) and `CrestParserTest.kt` (9 JUnit tests).
- **Phase 4 — Networking, Diagnostics & Settings Upgrade:**
  - `CrestAccessDiagnostics.kt`: pure-Kotlin classifier for HTTP 200 HTML, Cloudflare challenge pages (without assuming all 403/503 are Cloudflare), HTTP 403/429/503/other errors, empty responses, unexpected JSON, timeouts, network errors, secret redaction, and `cf_clearance` / `__cf_bm` rejection.
  - `CrestNetwork.kt`: centralized HTTPS layer wrapping CloudStream's `app.get(...)` behind an injectable `CrestHttpTransport` for deterministic unit testing, consistent headers, redirects, timeouts, and optional authorized API credentials.
  - `CrestDataSource.kt`: `CrestDataSource` interface + `HtmlCrestDataSource` keeping homepage, search, detail, and video source retrieval independent for future authorized JSON API support.
  - `CrestSettings.kt` & `CrestSettingsFragment.kt`: CloudStream `openSettings` dialog with connection status, **Test Connection** button, optional authorized API base URL / API key / Bearer token fields, and **Clear Settings** button.
  - `CrestPlugin.kt` & `CrestProvider.kt`: wired to `CrestSettings` and `HtmlCrestDataSource`; `Crest/build.gradle.kts` bumped to `version = 2`.
  - `CrestNetworkTest.kt`: 8 deterministic unit test methods covering HTTP 200, Cloudflare challenge detection, 403/429/503/404, empty body, unexpected JSON, timeouts, secret redaction, challenge-cookie rejection, and mocked `HtmlCrestDataSource` operations.

## Security & architecture limitations
- **No anti-bot bypass:** Crest does not solve CAPTCHAs, harvest/replay Cloudflare clearance cookies, spoof browser fingerprints, or rotate proxies.
- **Settings storage:** `CrestSettings` uses standard Android app-private `SharedPreferences` (`MODE_PRIVATE`), which is **not** hardware-encrypted by the plugin (omitting extra crypto libraries to keep the `.cs3` small and dependency-free).
- **Authorized JSON API:** `CrestDataSource` is ready for a future authorized JSON API implementation once the website owner provides documented endpoints and JSON schemas. No API endpoints or fields were invented.

## Build verification status
- **Previous CI build (v1):** Passed on GitHub Actions (`:Crest:testDebugUnitTest`, `make makePluginsJson`, published `Crest.cs3` and `plugins.json` to `builds` branch).
- **Networking upgrade (v2):** Not yet pushed or built — run `git status`, commit, and push to trigger GitHub Actions and verify both `CrestParserTest` and `CrestNetworkTest`.

## Next steps
1. Review local changes with `git status` / `git diff`.
2. Commit and push to `main` to trigger GitHub Actions (`:Crest:testDebugUnitTest` and `make makePluginsJson`).
3. Update `Crest` in CloudStream and check the new **Crest Settings** dialog (**Test Connection** button).
4. On the website owner side, either allow standard HTTPS requests to read-only catalogue endpoints or provide a documented authorized JSON API.
