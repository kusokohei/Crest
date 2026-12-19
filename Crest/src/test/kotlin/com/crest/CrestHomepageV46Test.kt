package com.crest

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CrestHomepageV46Test {
    private val baseUrl = "https://uncutmaza.cc"
    private val rootUrl = "https://uncutmaza.cc/"

    private class InMemoryStorage : ImportedPageStorage {
        val data = mutableMapOf<String, String>()
        override fun keys(): Set<String> = data.keys.toSet()
        override fun read(key: String): String? = data[key]
        override fun write(key: String, value: String) {
            data[key] = value
        }
        override fun delete(key: String) {
            data.remove(key)
        }
        override fun clear() {
            data.clear()
        }
    }

    private class FakeStore : CrestKeyValueStore {
        val data = mutableMapOf<String, String>()
        override fun getString(key: String): String? = data[key]
        override fun putString(key: String, value: String) {
            data[key] = value
        }
        override fun clear() {
            data.clear()
        }
    }

    private fun listingHtml(
        cards: List<Pair<String, String>>,
        title: String = "UncutMaza Home"
    ): String {
        val body = cards.joinToString("\n") { (href, cardTitle) ->
            """
            <a href="$href" data-title="$cardTitle">
              <img class="video-main-thumb" src="/thumb.jpg">
              <span class="hd-video">HD</span>
            </a>
            """.trimIndent()
        }
        return "<html><head><title>$title</title></head><body><main>$body</main></body></html>"
    }

    private fun detailHtml(title: String): String = """
        <html><head><title>Detail - UncutMaza</title></head><body>
          <h1 class="entry-title">$title</h1>
          <a href="/recommended" data-title="Recommended Movie 1080p"></a>
        </body></html>
    """.trimIndent()

    private fun challengeHtml(): String = """
        <html><head><title>Just a moment...</title></head><body>
          <div id="challenge-form">Enable JavaScript and cookies to continue</div>
        </body></html>
    """.trimIndent()

    private fun readiness(
        url: String = rootUrl,
        title: String = "UncutMaza",
        readyState: String = "complete",
        bodyTextLength: Int = 200,
        cardCount: Int = 4,
        hasDetailTitle: Boolean = false,
        videoCount: Int = 0,
        bodyTextSample: String = "Latest videos",
        challengeDetected: Boolean = false
    ) = WebViewReadiness(
        url = url,
        title = title,
        readyState = readyState,
        bodyTextLength = bodyTextLength,
        cardCount = cardCount,
        hasDetailTitle = hasDetailTitle,
        videoCount = videoCount,
        bodyTextSample = bodyTextSample,
        challengeDetected = challengeDetected
    )

    private fun probe(
        url: String = rootUrl,
        title: String = "UncutMaza Home",
        readyState: String = "complete",
        html: String,
        bodyTextLength: Int = 300,
        cardCount: Int = 0,
        hasDetailTitle: Boolean = false,
        videoCount: Int = 0,
        bodyTextSample: String = "Latest videos",
        challengeDetected: Boolean = false
    ) = WebViewPageProbe(
        url = url,
        title = title,
        readyState = readyState,
        html = html,
        bodyTextLength = bodyTextLength,
        cardCount = cardCount,
        hasDetailTitle = hasDetailTitle,
        videoCount = videoCount,
        bodyTextSample = bodyTextSample,
        challengeDetected = challengeDetected
    )

    // ---------- Automatic detection / stability ----------

    @Test
    fun detector_requiresTwoConsecutiveStableLightweightChecksOnRootHomepage() {
        val detector = HomepageAutoImportDetector()

        val first = detector.observe(readiness(cardCount = 5))
        assertEquals(HomepageAutoImportState.HOMEPAGE_LISTING_DETECTED, first.state)
        assertEquals(5, first.cardCount)
        assertFalse("One check is never enough to capture", first.shouldCapture)

        val second = detector.observe(readiness(cardCount = 5))
        assertEquals(HomepageAutoImportState.HOMEPAGE_LISTING_DETECTED, second.state)
        assertEquals(5, second.cardCount)
        assertTrue("The same count on the next check confirms stability", second.shouldCapture)

        // After consuming a confirmed listing, another pair is required for another capture.
        val third = detector.observe(readiness(cardCount = 5))
        assertFalse(third.shouldCapture)

        // A changing count resets the confirmation: 3, 4, 4 captures only on the third check.
        detector.reset()
        assertFalse(detector.observe(readiness(cardCount = 3)).shouldCapture)
        assertFalse(detector.observe(readiness(cardCount = 4)).shouldCapture)
        assertTrue(detector.observe(readiness(cardCount = 4)).shouldCapture)
    }

    @Test
    fun detector_acceptsWwwRootAsCanonicalHomepage_butNeverDetailOrSearchPages() {
        val detector = HomepageAutoImportDetector()
        assertFalse(detector.observe(readiness(url = "https://www.uncutmaza.cc/")).shouldCapture)
        val wwwConfirmed = detector.observe(readiness(url = "https://www.uncutmaza.cc"))
        assertTrue(wwwConfirmed.shouldCapture)

        // Detail page (including one with recommendation cards) never qualifies.
        detector.reset()
        val detail = detector.observe(readiness(hasDetailTitle = true, cardCount = 10))
        assertEquals(HomepageAutoImportState.WEBSITE_BROWSING, detail.state)
        assertFalse(detail.shouldCapture)
        assertFalse(detector.observe(readiness(hasDetailTitle = true, cardCount = 10)).shouldCapture)

        // Non-root page resets any pending home confirmation.
        detector.reset()
        assertFalse(detector.observe(readiness()).shouldCapture)
        val search = detector.observe(readiness(url = "$baseUrl/?s=avatar"))
        assertEquals(HomepageAutoImportState.WEBSITE_BROWSING, search.state)
        assertFalse("Non-root page must reset pending stability", detector.observe(readiness()).shouldCapture)
        assertTrue(detector.observe(readiness()).shouldCapture)

        // HTTP or unrelated hosts never qualify, even with cards.
        detector.reset()
        assertEquals(
            HomepageAutoImportState.WEBSITE_BROWSING,
            detector.observe(readiness(url = "http://uncutmaza.cc/")).state
        )
        assertEquals(
            HomepageAutoImportState.WEBSITE_BROWSING,
            detector.observe(readiness(url = "https://example.com/")).state
        )
        assertEquals(
            HomepageAutoImportState.WAITING_FOR_WEBSITE,
            detector.observe(readiness(url = "about:blank", cardCount = 0)).state
        )
    }

    @Test
    fun detector_challenge_resetsStability_andNoCardsStateIsHonest() {
        val detector = HomepageAutoImportDetector()
        assertFalse(detector.observe(readiness(cardCount = 4)).shouldCapture)

        val challenge = detector.observe(
            readiness(
                url = rootUrl,
                title = "Just a moment...",
                cardCount = 4,
                bodyTextSample = "Enable JavaScript and cookies to continue"
            )
        )
        assertEquals(HomepageAutoImportState.VERIFICATION_REQUIRED, challenge.state)
        assertFalse(challenge.shouldCapture)

        // Stability has to be re-established after verification.
        assertFalse(detector.observe(readiness(cardCount = 4)).shouldCapture)
        assertTrue(detector.observe(readiness(cardCount = 4)).shouldCapture)

        // Strong DOM flag also triggers verification state.
        detector.reset()
        assertEquals(
            HomepageAutoImportState.VERIFICATION_REQUIRED,
            detector.observe(readiness(challengeDetected = true)).state
        )

        // Root complete with zero cards is distinct from waiting for the website.
        detector.reset()
        assertEquals(
            HomepageAutoImportState.NO_VIDEO_CARDS_DETECTED,
            detector.observe(readiness(cardCount = 0)).state
        )
        assertEquals(
            HomepageAutoImportState.WAITING_FOR_WEBSITE,
            detector.observe(readiness(cardCount = 0, readyState = "interactive")).state
        )
        assertEquals(
            HomepageAutoImportState.WAITING_FOR_WEBSITE,
            detector.observe(readiness(cardCount = 4, readyState = "loading")).state
        )
        assertEquals(
            HomepageAutoImportState.WAITING_FOR_WEBSITE,
            detector.observe(null).state
        )
    }

    // ---------- Capture validation / outerHTML / hash ----------

    @Test
    fun captureValidation_usesActualParsedCardCountAndHashesHtml() {
        val html = listingHtml(
            listOf(
                "/movie/one" to "Movie One 1080p",
                "/movie/two" to "Movie Two 720p"
            )
        )
        // The lightweight probe's cardCount is deliberately wrong: the captured HTML is the
        // source of truth for parsed card count and success text.
        val check = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(html = html, cardCount = 99)
        )
        assertTrue(check is HomepageCaptureCheck.Accepted)
        val accepted = check as HomepageCaptureCheck.Accepted
        assertEquals(rootUrl, accepted.url)
        assertEquals(2, accepted.cardCount)
        assertEquals("UncutMaza Home", accepted.title)
        assertEquals(ImportedPagesStore.contentHash(html), accepted.contentHash)
        assertEquals(64, accepted.contentHash.length)
        assertEquals(
            "Homepage imported — 2 videos detected.",
            CrestHomepageAutoImport.successMessage(accepted.cardCount)
        )

        // www URL is canonicalized to the apex root.
        val www = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = "https://www.uncutmaza.cc/", html = html)
        )
        assertTrue(www is HomepageCaptureCheck.Accepted)
        assertEquals(rootUrl, (www as HomepageCaptureCheck.Accepted).url)
    }

    @Test
    fun captureValidation_rejectsDetailChallengeEmptySkeletonNonRootAndNoCards() {
        val detailWithRelatedCards = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(html = detailHtml("Download Sample Movie 1080p"), hasDetailTitle = true, cardCount = 1)
        )
        assertTrue(detailWithRelatedCards is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.IMPORT_FAILED,
            (detailWithRelatedCards as HomepageCaptureCheck.Rejected).state
        )
        assertTrue(detailWithRelatedCards.reason.contains("h1.entry-title"))

        // Even if the readiness flag missed it, the captured HTML h1.entry-title rejects it.
        val detailHtmlOnly = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(html = detailHtml("Download Sample Movie 1080p"), hasDetailTitle = false, cardCount = 1)
        )
        assertTrue(detailHtmlOnly is HomepageCaptureCheck.Rejected)
        assertTrue((detailHtmlOnly as HomepageCaptureCheck.Rejected).reason.contains("h1.entry-title"))

        val challenge = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(title = "Just a moment...", html = challengeHtml(), bodyTextSample = "Verify you are human")
        )
        assertTrue(challenge is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.VERIFICATION_REQUIRED,
            (challenge as HomepageCaptureCheck.Rejected).state
        )

        val empty = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(html = "<html><head></head><body></body></html>", cardCount = 0)
        )
        assertTrue(empty is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.IMPORT_FAILED,
            (empty as HomepageCaptureCheck.Rejected).state
        )

        val nonRoot = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = "$baseUrl/movie/sample", html = listingHtml(listOf("/x" to "X 1080p")), cardCount = 1)
        )
        assertTrue(nonRoot is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.IMPORT_FAILED,
            (nonRoot as HomepageCaptureCheck.Rejected).state
        )

        val noCards = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(html = "<html><head><title>UncutMaza</title></head><body><p>No listing yet</p></body></html>", cardCount = 0)
        )
        assertTrue(noCards is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.NO_VIDEO_CARDS_DETECTED,
            (noCards as HomepageCaptureCheck.Rejected).state
        )

        val nullProbe = CrestHomepageAutoImport.checkCapturedHomepage(null)
        assertTrue(nullProbe is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.IMPORT_FAILED,
            (nullProbe as HomepageCaptureCheck.Rejected).state
        )
    }

    @Test
    fun scripts_lightweightAutoProbeNeverSerializesHtml_andCaptureReadsItOnce() {
        val lightweight = CrestHomepageAutoImport.READINESS_SCRIPT
        assertTrue(lightweight.contains("challengeDetected"))
        assertTrue(lightweight.contains("a[data-title]"))
        assertTrue(lightweight.contains("h1.entry-title"))
        assertFalse("Automatic polling must not serialize outerHTML", lightweight.contains("outerHTML"))
        assertFalse(lightweight.contains("cookie", ignoreCase = true))
        assertFalse(lightweight.contains("localStorage", ignoreCase = true))
        assertNotNull(CrestHomepageAutoImport.CAPTURE_SCRIPT)
        assertTrue(CrestHomepageAutoImport.CAPTURE_SCRIPT.contains("outerHTML"))
        assertEquals(CrestImportReadiness.PROBE_SCRIPT, CrestHomepageAutoImport.CAPTURE_SCRIPT)

        val mapper = ObjectMapper()
        val readinessRaw = mapper.writeValueAsString(
            mapOf(
                "url" to rootUrl,
                "title" to "Just a moment...",
                "readyState" to "complete",
                "bodyTextLength" to 80,
                "cardCount" to 0,
                "hasDetailTitle" to false,
                "videoCount" to 0,
                "challengeDetected" to true,
                "bodyTextSample" to "Verification"
            )
        )
        val decoded = CrestJavascriptResult.decodeReadiness(readinessRaw)
        assertNotNull(decoded)
        assertTrue(decoded!!.challengeDetected)

        val probeRaw = mapper.writeValueAsString(
            mapOf(
                "url" to rootUrl,
                "title" to "UncutMaza",
                "readyState" to "complete",
                "html" to listingHtml(listOf("/one" to "One 1080p")),
                "bodyTextLength" to 100,
                "cardCount" to 1,
                "hasDetailTitle" to false,
                "videoCount" to 0,
                "challengeDetected" to true,
                "bodyTextSample" to "Latest"
            )
        )
        val decodedProbe = CrestJavascriptResult.decodeProbe(probeRaw)
        assertNotNull(decodedProbe)
        assertTrue(decodedProbe!!.challengeDetected)
        // Malformed callbacks still fail closed.
        assertNull(CrestJavascriptResult.decodeProbe("\"<html></html>\""))
        assertNull(CrestJavascriptResult.decodeReadiness("not json"))
    }

    // ---------- Snapshot store: hash, unchanged dedup, root detail rejection ----------

    @Test
    fun store_unchangedHomepageKeepsTimestampAndDoesNotRewriteStorage() {
        var now = 1_000L
        val storage = InMemoryStorage()
        val store = ImportedPagesStore(storage, clock = { now })
        val html = listingHtml(
            listOf("/movie/one" to "Movie One 1080p", "/movie/two" to "Movie Two 720p")
        )

        val first = store.save(baseUrl, html)
        assertTrue(first is ImportSaveResult.Success)
        first as ImportSaveResult.Success
        assertTrue(first.changed)
        assertEquals(1_000L, first.snapshot.importedAtMillis)
        assertEquals(ImportedPagesStore.contentHash(html), first.snapshot.contentHash)
        assertEquals(rootUrl, first.snapshot.url)
        assertEquals(ImportedPageType.LISTING, first.snapshot.pageType)
        assertEquals(2, first.snapshot.cardCount)
        val rawAfterFirst = storage.data.values.single()

        now = 2_500L
        val second = store.save(rootUrl, html)
        assertTrue(second is ImportSaveResult.Success)
        second as ImportSaveResult.Success
        assertFalse("Identical homepage content must be reported as unchanged", second.changed)
        assertEquals("Unchanged save must not replace the stored timestamp", 1_000L, second.snapshot.importedAtMillis)
        assertEquals(first.snapshot.contentHash, second.snapshot.contentHash)
        assertEquals("Unchanged save must not rewrite storage", rawAfterFirst, storage.data.values.single())
        assertEquals(1_000L, store.lastImported()?.importedAtMillis)
        assertEquals(first.snapshot.contentHash, (store.findHomepage() as HomepageSnapshotLookup.Found).snapshot.contentHash)

        // Changed listing content is persisted with a new timestamp/hash and card count.
        val changedHtml = listingHtml(
            listOf(
                "/movie/one" to "Movie One 1080p",
                "/movie/two" to "Movie Two 720p",
                "/movie/three" to "Movie Three 720p"
            )
        )
        now = 3_000L
        val third = store.save(rootUrl, changedHtml)
        assertTrue(third is ImportSaveResult.Success)
        third as ImportSaveResult.Success
        assertTrue(third.changed)
        assertEquals(3_000L, third.snapshot.importedAtMillis)
        assertEquals(3, third.snapshot.cardCount)
        assertNotEquals(first.snapshot.contentHash, third.snapshot.contentHash)
    }

    @Test
    fun store_legacyCrest2HomepageStillLoadsAndDeduplicatesByDerivedHash() {
        val html = listingHtml(listOf("/legacy" to "Legacy Movie 1080p"))
        val storage = InMemoryStorage()
        val key = sha256(rootUrl)
        val legacyRaw = buildString {
            append("CREST2\n").append(rootUrl).append('\n')
            append("5000\n")
            append("LISTING\n1\n")
            append(Base64.getEncoder().encodeToString("Legacy Home".toByteArray(Charsets.UTF_8))).append('\n')
            append(html)
        }
        storage.data[key] = legacyRaw
        var now = 10_000L
        val store = ImportedPagesStore(storage, clock = { now })

        val lookup = store.findHomepage()
        assertTrue(lookup is HomepageSnapshotLookup.Found)
        val snapshot = (lookup as HomepageSnapshotLookup.Found).snapshot
        // Validation re-derives the title from the parsed HTML even for legacy entries.
        assertEquals("UncutMaza Home", snapshot.title)
        assertEquals(ImportedPagesStore.contentHash(html), snapshot.contentHash)

        now = 11_000L
        val again = store.save(rootUrl, html)
        assertTrue(again is ImportSaveResult.Success)
        again as ImportSaveResult.Success
        assertFalse(again.changed)
        assertEquals(5_000L, again.snapshot.importedAtMillis)
        assertEquals(legacyRaw, storage.data[key])
    }

    @Test
    fun store_rootDetailPageWithRelatedCardsIsRejected() {
        val storage = InMemoryStorage()
        val store = ImportedPagesStore(storage, clock = { 1_000L })
        val result = store.save(rootUrl, detailHtml("Download Sample Movie 1080p"))
        assertTrue(result is ImportSaveResult.Rejected)
        assertTrue((result as ImportSaveResult.Rejected).message.contains("h1.entry-title"))
        assertTrue(storage.data.isEmpty())
        assertTrue(store.findHomepage() is HomepageSnapshotLookup.Missing)
    }

    private fun sha256(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ---------- Refresh gating / UI state text / settings toggle ----------

    @Test
    fun refreshGating_runsHostRefreshOnlyForChangedPersistedHomepage() {
        val html = listingHtml(listOf("/one" to "One 1080p", "/two" to "Two 720p"))
        val snapshot = ImportedPageSnapshot(
            url = rootUrl,
            html = html,
            importedAtMillis = 1_000L,
            pageType = ImportedPageType.LISTING,
            title = "Home",
            cardCount = 2,
            contentHash = ImportedPagesStore.contentHash(html)
        )

        var calls = 0
        assertEquals(
            HomepageRefreshOutcome.REFRESHED,
            CrestHomepageAutoImport.refreshHomeAfterImport(snapshot, changed = true) {
                calls++
                true
            }
        )
        assertEquals(1, calls)

        assertEquals(
            HomepageRefreshOutcome.SKIPPED_UNCHANGED,
            CrestHomepageAutoImport.refreshHomeAfterImport(snapshot, changed = false) {
                calls++
                true
            }
        )
        assertEquals("Unchanged snapshot must not refresh again", 1, calls)

        assertEquals(
            HomepageRefreshOutcome.UNAVAILABLE,
            CrestHomepageAutoImport.refreshHomeAfterImport(snapshot, changed = true) {
                calls++
                false
            }
        )
        assertEquals(2, calls)

        assertEquals(
            HomepageRefreshOutcome.UNAVAILABLE,
            CrestHomepageAutoImport.refreshHomeAfterImport(snapshot, changed = true) {
                throw IllegalStateException("host missing")
            }
        )

        val detail = snapshot.copy(url = "$baseUrl/movie/one", pageType = ImportedPageType.DETAIL, cardCount = 0)
        assertEquals(
            HomepageRefreshOutcome.NOT_HOMEPAGE,
            CrestHomepageAutoImport.refreshHomeAfterImport(detail, changed = true) {
                calls++
                true
            }
        )
        val cardless = snapshot.copy(cardCount = 0)
        assertEquals(
            HomepageRefreshOutcome.NOT_HOMEPAGE,
            CrestHomepageAutoImport.refreshHomeAfterImport(cardless, changed = true) {
                calls++
                true
            }
        )
        assertEquals("Only eligible changed homepage snapshots may refresh", 2, calls)
        assertEquals(
            "Homepage imported. Return to Crest and refresh Latest Videos.",
            CrestHomepageAutoImport.REFRESH_FALLBACK_MESSAGE
        )
    }

    @Test
    fun uiStates_coverRequiredLabelsSuccessTextAndFallback() {
        assertEquals(
            listOf(
                "Waiting for website",
                "Verification required",
                "Website browsing",
                "Homepage listing detected",
                "Importing homepage",
                "Homepage imported",
                "No video cards detected",
                "Import failed"
            ),
            HomepageAutoImportState.values().map { it.displayName }
        )
        for (state in HomepageAutoImportState.values()) {
            val text = CrestHomepageAutoImport.statusText(state)
            assertTrue(
                "Status text for $state should start with its exact label: $text",
                text.startsWith(state.displayName)
            )
        }
        assertEquals(
            "Homepage imported — 7 videos detected.",
            CrestHomepageAutoImport.statusText(HomepageAutoImportState.HOMEPAGE_IMPORTED, 7)
        )
        assertEquals(
            "Homepage imported — 7 videos detected.",
            CrestHomepageAutoImport.successMessage(7)
        )
        assertTrue(
            CrestHomepageAutoImport.statusText(
                HomepageAutoImportState.HOMEPAGE_IMPORTED,
                detail = CrestHomepageAutoImport.REFRESH_FALLBACK_MESSAGE
            ).contains("Return to Crest and refresh Latest Videos.")
        )
        assertEquals(
            "Import failed: Page HTML is too large to store.",
            CrestHomepageAutoImport.statusText(
                HomepageAutoImportState.IMPORT_FAILED,
                detail = "Page HTML is too large to store."
            )
        )
        assertTrue(
            CrestHomepageAutoImport.statusText(
                HomepageAutoImportState.HOMEPAGE_LISTING_DETECTED,
                12
            ).contains("12")
        )
    }

    @Test
    fun settings_autoImportHomepageDefaultsEnabledAndPersistsToggle() {
        val store = FakeStore()
        CrestSettings.initForTest(store)
        try {
            assertTrue("Automatic homepage import must default to enabled", CrestSettings.isAutoImportHomepageEnabled())
            CrestSettings.setAutoImportHomepageEnabled(false)
            assertEquals("false", store.data["auto_import_homepage"])
            assertFalse(CrestSettings.isAutoImportHomepageEnabled())
            CrestSettings.setAutoImportHomepageEnabled(true)
            assertEquals("true", store.data["auto_import_homepage"])
            assertTrue(CrestSettings.isAutoImportHomepageEnabled())

            CrestSettings.setAutoImportHomepageEnabled(false)
            CrestSettings.clear()
            assertTrue("Reset settings returns to the enabled default", CrestSettings.isAutoImportHomepageEnabled())
        } finally {
            CrestSettings.initForTest(FakeStore())
        }
    }
}
