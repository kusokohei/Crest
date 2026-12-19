package com.crest

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CrestWebViewPerformanceTest {

    // ---------- Reusable per-Activity slot (no duplicate init, invalid Activity) ----------

    @Test
    fun slot_reusesInstanceWithoutDuplicateInitForSameValidOwner() {
        var now = 1_000L
        val slot = CrestActivitySlot<String>(clock = { now })
        val destroyed = mutableListOf<String>()
        var factoryCalls = 0

        val first = slot.obtain(
            ownerId = "activity-A",
            ownerValid = true,
            factory = {
                factoryCalls++
                now = 1_040L
                "webview-A"
            },
            destroy = { destroyed.add(it) }
        )
        assertNotNull(first)
        assertTrue(first!!.created)
        assertEquals("webview-A", first.value)
        assertEquals(40L, first.initDurationMs)
        assertEquals(1, first.initCount)

        now = 2_000L
        val second = slot.obtain(
            ownerId = "activity-A",
            ownerValid = true,
            factory = {
                factoryCalls++
                "unexpected"
            },
            destroy = { destroyed.add(it) }
        )
        assertNotNull(second)
        assertFalse(second!!.created)
        assertSame(first.value, second.value)
        assertEquals(40L, second.initDurationMs)
        assertEquals(1, second.initCount)
        assertEquals("Only one WebView init may happen for a valid Activity", 1, factoryCalls)
        assertTrue(destroyed.isEmpty())
        assertEquals(1, slot.currentInitCount)
        assertSame("webview-A", slot.peek("activity-A", true))
    }

    @Test
    fun slot_neverReusesInstanceForInvalidOrDifferentActivity() {
        val slot = CrestActivitySlot<String>(clock = { 0L })
        val events = mutableListOf<String>()

        val first = slot.obtain(
            ownerId = "activity-A",
            ownerValid = true,
            factory = {
                events.add("create-1")
                "webview-1"
            },
            destroy = { events.add("destroy:$it") }
        )
        assertEquals("webview-1", first?.value)

        // Destroyed/finishing Activity: no reuse, no new init, old instance destroyed.
        val invalid = slot.obtain(
            ownerId = "activity-A",
            ownerValid = false,
            factory = {
                events.add("create-invalid")
                "must-not-exist"
            },
            destroy = { events.add("destroy:$it") }
        )
        assertNull(invalid)
        assertEquals(listOf("create-1", "destroy:webview-1"), events)
        assertNull(slot.peek("activity-A", true))

        // A valid Activity with a new identity gets a fresh instance.
        events.clear()
        val second = slot.obtain(
            ownerId = "activity-B",
            ownerValid = true,
            factory = {
                events.add("create-2")
                "webview-2"
            },
            destroy = { events.add("destroy:$it") }
        )
        assertEquals("webview-2", second?.value)
        assertEquals(listOf("create-2"), events)

        // Opening from another Activity destroys the old WebView *before* creating the new one.
        events.clear()
        val third = slot.obtain(
            ownerId = "activity-C",
            ownerValid = true,
            factory = {
                events.add("create-3")
                "webview-3"
            },
            destroy = { events.add("destroy:$it") }
        )
        assertEquals("webview-3", third?.value)
        assertEquals(listOf("destroy:webview-2", "create-3"), events)
        assertNull(slot.peek("activity-B", true))
        assertSame("webview-3", slot.peek("activity-C", true))

        // Releasing another owner does not release the current instance.
        assertNull(slot.release(ownerId = "activity-B", destroy = { events.add("destroy:$it") }))
        assertSame("webview-3", slot.peek("activity-C", true))
        assertEquals("webview-3", slot.release(ownerId = "activity-C", destroy = { events.add("destroy:$it") }))
        assertNull(slot.peek("activity-C", true))
        assertEquals("destroy:webview-3", events.last())
    }

    // ---------- Reopen / navigation state reuse decisions ----------

    @Test
    fun reuse_doesNotReloadReusedAllowedPageOnlyLoadsFreshOrUnusableInstance() {
        val allowed: (String?) -> Boolean = { CrestImportedPages.isAllowedUrl(it) }

        // Fresh instance always loads the initial URL exactly once.
        assertTrue(CrestWebViewReuse.shouldLoadUrl(false, null, allowed))
        assertTrue(CrestWebViewReuse.shouldLoadUrl(false, "https://uncutmaza.cc/", allowed))

        // Reused instance keeps its current URL/history/scroll — no reload on reopen.
        assertFalse(CrestWebViewReuse.shouldLoadUrl(true, "https://uncutmaza.cc/", allowed))
        assertFalse(
            CrestWebViewReuse.shouldLoadUrl(
                true,
                "https://uncutmaza.cc/?s=avatar",
                allowed
            )
        )

        // Only an unusable/empty/disallowed reused instance needs a load.
        assertTrue(CrestWebViewReuse.shouldLoadUrl(true, null, allowed))
        assertTrue(CrestWebViewReuse.shouldLoadUrl(true, "about:blank", allowed))
        assertTrue(CrestWebViewReuse.shouldLoadUrl(true, "", allowed))
        assertTrue(CrestWebViewReuse.shouldLoadUrl(true, "https://example.com/", allowed))
    }

    @Test
    fun reuse_onlyEnablesImportForAllowedCompletedExistingPage() {
        val allowed: (String?) -> Boolean = { CrestImportedPages.isAllowedUrl(it) }
        assertTrue(
            CrestWebViewReuse.canImportExistingPage(
                "https://uncutmaza.cc/",
                progress = 100,
                navigationFailed = false,
                isAllowedUrl = allowed
            )
        )
        assertFalse(
            CrestWebViewReuse.canImportExistingPage(
                "https://uncutmaza.cc/",
                progress = 99,
                navigationFailed = false,
                isAllowedUrl = allowed
            )
        )
        assertFalse(
            CrestWebViewReuse.canImportExistingPage(
                "https://uncutmaza.cc/",
                progress = 100,
                navigationFailed = true,
                isAllowedUrl = allowed
            )
        )
        assertFalse(
            CrestWebViewReuse.canImportExistingPage(
                "about:blank",
                progress = 100,
                navigationFailed = false,
                isAllowedUrl = allowed
            )
        )
    }

    // ---------- Staged timing and honest state labels ----------

    @Test
    fun browserStates_useExactRequiredLabels() {
        assertEquals("Initializing browser", CrestBrowserState.INITIALIZING.label)
        assertEquals("Connecting to website", CrestBrowserState.CONNECTING.label)
        assertEquals("Rendering page", CrestBrowserState.RENDERING.label)
        assertEquals("Page visible", CrestBrowserState.VISIBLE.label)
        assertEquals("Page ready", CrestBrowserState.READY.label)
        assertEquals("Connection failed", CrestBrowserState.FAILED.label)

        assertEquals("0.0s", CrestBrowserStatus.formatDuration(0L))
        assertEquals("0.4s", CrestBrowserStatus.formatDuration(400L))
        assertEquals("2.4s", CrestBrowserStatus.formatDuration(2_400L))
        assertEquals("59.9s", CrestBrowserStatus.formatDuration(59_999L))
        assertEquals("1m 00s", CrestBrowserStatus.formatDuration(60_000L))
        assertEquals("1m 02s", CrestBrowserStatus.formatDuration(62_000L))
        assertTrue(
            CrestBrowserStatus.line(CrestBrowserState.RENDERING, 2_400L)
                .startsWith("Rendering page — 2.4s")
        )
        assertTrue(
            CrestBrowserStatus.line(CrestBrowserState.FAILED, 800L, "timeout")
                .contains("Connection failed — 0.8s — timeout")
        )
        // Negative/clock-skew values are clamped rather than showing negative time.
        assertEquals("0.0s", CrestBrowserStatus.formatDuration(-500L))
    }

    @Test
    fun timing_measuresSeparateStagesWithInjectedClockAndSanitizedDiagnostics() {
        var now = 10_000L
        val timing = CrestWebViewTiming(clock = { now })

        timing.markInitialized(120L)
        now = 10_200L
        timing.markNavigationStarted()

        // Progress marks Rendering without discarding the navigation origin.
        now = 10_500L
        timing.markRendering()
        assertEquals(CrestBrowserState.RENDERING, timing.state)

        now = 10_900L
        timing.markFirstVisible()
        assertEquals(CrestBrowserState.VISIBLE, timing.state)
        assertEquals(700L, timing.elapsedLoadingMs())

        // Later progress/commit callbacks must not overwrite the first visible time.
        now = 11_100L
        timing.markRendering()
        timing.markFirstVisible()
        assertEquals(CrestBrowserState.VISIBLE, timing.state)

        now = 12_000L
        timing.markPageFinished()
        assertEquals(CrestBrowserState.READY, timing.state)
        assertEquals(1_800L, timing.elapsedLoadingMs())

        now = 12_400L
        timing.markImportReady()
        timing.markHtmlImportDuration(35L)
        now = 12_900L

        val diagnostics = timing.diagnostics()
        assertTrue(diagnostics.contains("init=120ms"))
        assertTrue(diagnostics.contains("navigationStart=+200ms"))
        assertTrue(diagnostics.contains("firstVisible=+900ms"))
        assertTrue(diagnostics.contains("mainFrameComplete=+2000ms"))
        assertTrue(diagnostics.contains("importReadiness=+2400ms"))
        assertTrue(diagnostics.contains("htmlImport=35ms"))
        // Diagnostics contain only fixed labels, offsets, and millisecond values.
        assertFalse(diagnostics.contains("http"))
        assertFalse(diagnostics.contains("uncutmaza"))
        assertFalse(diagnostics.contains(".cc"))
        assertFalse(diagnostics.contains("cookie", ignoreCase = true))
        assertTrue(
            diagnostics.matches(
                Regex("^[A-Za-z:;=+\\-0-9 msn/a]+$")
            )
        )

        // A new navigation resets per-navigation stages but keeps the init measurement.
        now = 13_000L
        timing.markNavigationStarted()
        assertEquals(CrestBrowserState.CONNECTING, timing.state)
        val reset = timing.diagnostics()
        assertTrue(reset.contains("init=120ms"))
        assertTrue(reset.contains("firstVisible=n/a"))
        assertTrue(reset.contains("mainFrameComplete=n/a"))
        assertTrue(reset.contains("importReadiness=n/a"))
        assertTrue(reset.contains("htmlImport=n/a"))

        timing.markFailed()
        assertEquals(CrestBrowserState.FAILED, timing.state)
    }

    // ---------- Lightweight readiness probe / import behavior ----------

    @Test
    fun readinessScript_isLightweightAndNeverSerializesHtml() {
        val script = CrestImportReadiness.READINESS_SCRIPT
        assertTrue(script.contains("readyState"))
        assertTrue(script.contains("a[data-title]"))
        assertTrue(script.contains("h1.entry-title"))
        assertFalse("Polling must not serialize outerHTML", script.contains("outerHTML"))
        assertFalse(script.contains("cookie", ignoreCase = true))
        assertNotEquals(CrestImportReadiness.PROBE_SCRIPT, script)

        // The full v4.2 probe remains intact for the single explicit-import serialization.
        assertTrue(CrestImportReadiness.PROBE_SCRIPT.contains("outerHTML"))
        assertEquals(8000L, CrestImportReadiness.MAX_RENDER_WAIT_MS)
        assertEquals(400L, CrestImportReadiness.POLL_INTERVAL_MS)
    }

    @Test
    fun decodeReadiness_decodesOnceAndRejectsNonObjects() {
        val mapper = ObjectMapper()
        val raw = mapper.writeValueAsString(
            mapOf(
                "url" to "https://uncutmaza.cc/",
                "title" to "UncutMaza",
                "readyState" to "interactive",
                "bodyTextLength" to 250,
                "cardCount" to 12,
                "hasDetailTitle" to false,
                "videoCount" to 0,
                "bodyTextSample" to "Latest videos"
            )
        )
        val snapshot = CrestJavascriptResult.decodeReadiness(raw)
        assertNotNull(snapshot)
        snapshot!!
        assertEquals("https://uncutmaza.cc/", snapshot.url)
        assertEquals("interactive", snapshot.readyState)
        assertEquals(12, snapshot.cardCount)
        assertTrue(snapshot.hasStructuralContent)
        assertFalse(snapshot.isComplete)
        assertTrue(snapshot.isInteractive)
        assertEquals(
            CrestImportReadiness.Readiness.READY,
            CrestImportReadiness.checkLightweight(snapshot)
        )

        // Same single-pass safety as the full probe.
        assertNull(CrestJavascriptResult.decodeReadiness(mapper.writeValueAsString(raw)))
        assertNull(CrestJavascriptResult.decodeReadiness(mapper.writeValueAsString("text")))
        assertNull(CrestJavascriptResult.decodeReadiness("null"))
        assertNull(CrestJavascriptResult.decodeReadiness(""))
        assertNull(CrestJavascriptResult.decodeReadiness("not json"))
        assertNull(CrestJavascriptResult.decodeReadiness("[1,2,3]"))
    }

    @Test
    fun checkLightweight_acceptsStructuralInteractiveContentAndRejectsIncompleteOrInvalid() {
        fun snapshot(
            url: String = "https://uncutmaza.cc/",
            readyState: String = "complete",
            cardCount: Int = 0,
            hasDetailTitle: Boolean = false,
            videoCount: Int = 0,
            bodyTextSample: String = "Latest videos"
        ) = WebViewReadiness(
            url = url,
            title = "UncutMaza",
            readyState = readyState,
            bodyTextLength = 120,
            cardCount = cardCount,
            hasDetailTitle = hasDetailTitle,
            videoCount = videoCount,
            bodyTextSample = bodyTextSample
        )

        // Complete page with cards is ready.
        assertEquals(
            CrestImportReadiness.Readiness.READY,
            CrestImportReadiness.checkLightweight(snapshot(cardCount = 3))
        )
        // Interactive DOM with structural content is ready: does not wait for thumbnails/ads.
        assertEquals(
            CrestImportReadiness.Readiness.READY,
            CrestImportReadiness.checkLightweight(snapshot(readyState = "interactive", cardCount = 3))
        )
        assertEquals(
            CrestImportReadiness.Readiness.READY,
            CrestImportReadiness.checkLightweight(
                snapshot(readyState = "interactive", hasDetailTitle = true, videoCount = 1)
            )
        )
        // Still loading, or complete without any structural content, keeps waiting.
        assertEquals(
            CrestImportReadiness.Readiness.WAIT,
            CrestImportReadiness.checkLightweight(snapshot(readyState = "loading", cardCount = 3))
        )
        assertEquals(
            CrestImportReadiness.Readiness.WAIT,
            CrestImportReadiness.checkLightweight(snapshot())
        )
        // Recognizable no-results text is structurally valid.
        assertEquals(
            CrestImportReadiness.Readiness.READY,
            CrestImportReadiness.checkLightweight(
                snapshot(bodyTextSample = "Sorry, but nothing matched your search terms.")
            )
        )
        // Allowed-origin enforcement.
        assertEquals(
            CrestImportReadiness.Readiness.INVALID_URL,
            CrestImportReadiness.checkLightweight(snapshot(url = "about:blank", cardCount = 1))
        )
        assertEquals(
            CrestImportReadiness.Readiness.INVALID_URL,
            CrestImportReadiness.checkLightweight(snapshot(url = "https://example.com/", cardCount = 1))
        )
        assertEquals(
            CrestImportReadiness.Readiness.WAIT,
            CrestImportReadiness.checkLightweight(null)
        )
    }

    @Test
    fun fullProbeForImport_acceptsInteractiveStructuralPageButPreservesV42CompleteRules() {
        val listingHtml =
            "<html><body><a href=\"/video\" data-title=\"Video 1080p\">Video</a></body></html>"
        fun probe(readyState: String, html: String = listingHtml, cardCount: Int = 1) =
            WebViewPageProbe(
                url = "https://uncutmaza.cc/",
                title = "UncutMaza",
                readyState = readyState,
                html = html,
                bodyTextLength = 100,
                cardCount = cardCount,
                hasDetailTitle = false,
                videoCount = 0,
                bodyTextSample = "Video"
            )

        val interactive = probe("interactive")
        // v4.2 readiness rule is preserved for existing callers/tests.
        assertFalse(CrestImportReadiness.isReadyForImport(interactive))
        assertEquals(CrestImportReadiness.Readiness.WAIT, CrestImportReadiness.check(interactive))
        // The import path accepts a structurally valid interactive DOM without waiting for load.
        assertTrue(CrestImportReadiness.isReadyForImportIncludingEarly(interactive))
        assertTrue(CrestImportReadiness.isReadyForImportIncludingEarly(probe("complete")))

        // Structural validity is still required, and the empty skeleton is still rejected.
        assertFalse(
            CrestImportReadiness.isReadyForImportIncludingEarly(
                probe("interactive", html = "<html><body></body></html>", cardCount = 0)
            )
        )
        assertFalse(
            CrestImportReadiness.isReadyForImportIncludingEarly(
                probe(
                    "complete",
                    html = "<html><head></head><body></body></html>",
                    cardCount = 0
                )
            )
        )
        assertFalse(CrestImportReadiness.isReadyForImportIncludingEarly(probe("loading")))
        assertFalse(CrestImportReadiness.isReadyForImportIncludingEarly(null))
        assertFalse(
            CrestImportReadiness.isReadyForImportIncludingEarly(
                probe("interactive").copy(url = "about:blank")
            )
        )
    }

    // ---------- Source contract guards (single full-probe site, cache, no auto-reload) ----------

    private fun sourceFile(name: String): File? {
        val candidates = listOf(
            File("src/main/kotlin/com/crest/$name"),
            File("Crest/src/main/kotlin/com/crest/$name")
        )
        return candidates.firstOrNull { it.isFile }
    }

    @Test
    fun source_fullHtmlSerializationOnlyInExplicitImportProbeAndNoAutoReload() {
        val dialogSource = sourceFile("CrestWebsiteWebViewDialog.kt")?.readText()
        assertNotNull("Expected to locate CrestWebsiteWebViewDialog.kt source", dialogSource)
        val text = dialogSource!!

        // The full outerHTML probe is evaluated in exactly one place: serializeOnce() inside
        // the on-demand Import waiter. No browsing/loading/commit callback runs it.
        // Count executable references (lines whose trimmed form starts with the expression),
        // ignoring KDoc links like [CrestImportReadiness.PROBE_SCRIPT].
        val fullProbeReferences = text.lines().count {
            it.trim().startsWith("CrestImportReadiness.PROBE_SCRIPT") ||
                it.contains("evaluateJavascript(CrestImportReadiness.PROBE_SCRIPT")
        }
        assertEquals(1, fullProbeReferences)
        val commitIndex = text.indexOf("override fun onPageCommitVisible")
        val fullProbeIndex = text.lastIndexOf("CrestImportReadiness.PROBE_SCRIPT")
        assertTrue("Commit-visible path must exist", commitIndex >= 0)
        assertTrue("Full probe must be after commit-visible path", fullProbeIndex > commitIndex)
        assertTrue(text.contains("onPageCommitVisible"))

        // Lightweight script is used for polling and does not serialize HTML.
        val lightweightReferences = text.lines().count {
            it.trim().startsWith("CrestImportReadiness.READINESS_SCRIPT") ||
                it.contains("evaluateJavascript(CrestImportReadiness.READINESS_SCRIPT")
        }
        assertEquals(1, lightweightReferences)
        // No automatic reload calls during page lifecycle; reload only from explicit button.
        assertTrue(text.contains("private fun onReloadClicked"))
        assertEquals(
            "Only the explicit Reload button may call web.reload()",
            1,
            Regex("web\\.reload\\(\\)").findAll(text).count()
        )
        val reloadClickIndex = text.indexOf("private fun onReloadClicked")
        assertEquals(text.indexOf("web.reload()") > reloadClickIndex, true)

        // Timing uses elapsedRealtime and logs sanitized diagnostics.
        val timingSource = sourceFile("CrestBrowserTiming.kt")?.readText().orEmpty()
        assertTrue(timingSource.contains("SystemClock.elapsedRealtime()"))
        val managerSource = sourceFile("CrestWebsiteWebViewManager.kt")?.readText().orEmpty()
        assertTrue(managerSource.contains("WebSettings.LOAD_DEFAULT"))
        assertFalse(managerSource.contains("LOAD_CACHE_ELSE_NETWORK"))
        assertFalse(managerSource.contains("clearCache("))
        assertFalse(managerSource.contains("clearHistory("))
        assertFalse(managerSource.contains("deleteAllCookies("))
    }
}
