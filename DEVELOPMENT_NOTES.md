# Development Notes — Crest

## Completed
- **Phase 1 — Reference inspection:** Inspected `KSHITIJ8473/raghav` (`master`) and `recloudstream/TestPlugins` (`master`), compared AGP/Kotlin/CloudStream/Jackson versions, and checked the local Windows environment.
- **Phase 2 — Project scaffold:** Created the minimal single-provider `Crest` project in `c:\crest` with:
  - Official Gradle `8.12` wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/`).
  - Root `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `.gitignore`.
  - `Crest` module (`Crest/build.gradle.kts`, `AndroidManifest.xml`, `CrestPlugin.kt`, `CrestProvider.kt`, `CrestParser.kt`).
  - Deterministic JUnit tests (`CrestParserTest.kt`).
  - Conservative GitHub Actions workflow (`.github/workflows/build.yml`) using JDK 17 + Ubuntu runner + Android SDK (no Android Studio needed locally). Runs unit tests, builds `.cs3` + `plugins.json`, and uploads them as workflow artifacts without force-pushing or rewriting any branch.
  - `README.md` and this `DEVELOPMENT_NOTES.md`.

## Current status & blockers
1. **`CrestParser.kt` & `CrestProvider.kt` implemented from user-supplied HTML:**
   - Listing/search parsing uses `a[data-title]`, `.entry-header span`, `img.video-main-thumb` (`data-lazy-src` -> `data-src` -> `src`, skipping `data:image/svg+xml`), `.duration`, `.views`, `.rating-bar`, and `.hd-video`.
   - Search URL builder uses `https://uncutmaza.cc/?s={encodedQuery}`.
   - Detail-page parsing uses `h1.entry-title`, poster priority (`meta[property="og:image"]` -> `video[poster]` -> `img.video-main-thumb`), and `meta[name="description"]`.
   - Video source detection supports `video.js-fluid-player`, `video[src]`, `video source[src]`, and `iframe[src]`, while excluding elements inside `.wps-player__happy-inside`.
   - Unit tests added in `CrestParserTest.kt` (9 test methods covering listing, lazy thumbs, deduplication, search URL encoding, detail metadata, video/iframe detection, and ad overlay exclusion).
2. **Local builds / test execution not yet run:** This machine still does not have Android SDK or JDK 17 installed locally. Run the `Build Crest Extension` GitHub Actions workflow (`.github/workflows/build.yml`) after pushing to your GitHub repo to execute `:Crest:testDebugUnitTest` and build `Crest.cs3` + `plugins.json`.

## Build verification status
- **Not yet run locally** (no Android SDK / JDK 17 installed on this machine; GitHub Actions configured instead).
- **Still needs real-website verification:**
  - Confirm pagination URL format on `getMainPage` (`$mainUrl/page/$page`).
  - Confirm whether all detail pages serve direct `<video>` / `<source>` URLs or use third-party `<iframe>` embeds supported by CloudStream's built-in extractors.
  - Confirm whether any detail pages require a specific `Referer` header or load player sources dynamically via JavaScript.

## Next steps
1. Initialize Git locally (or connect your existing GitHub repository), review `git status`, commit, and push to `main`.
2. Open the **Actions** tab on GitHub and verify the **Build Crest Extension** workflow runs `:Crest:testDebugUnitTest` and `make makePluginsJson` cleanly.
3. Download `Crest.cs3` from the workflow artifacts and install it in CloudStream for real-device testing.
4. Confirm on the live site: homepage pagination (`/page/2`), search pagination URL format, whether player sources are static HTML or JS-injected, and whether any `<iframe>` embeds are handled by CloudStream's built-in extractors.
