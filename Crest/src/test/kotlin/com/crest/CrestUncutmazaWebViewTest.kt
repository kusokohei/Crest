package com.crest

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the WebView auto-import, readiness, diagnostics, and snapshot validation rules
 * for the real Uncutmaza listing cards (`.videos-list article.loop-video`), the seven
 * registered sections, and their `/page/N` pages. Uses the captured site fixtures.
 */
class CrestUncutmazaWebViewTest {
    private val baseUrl = "https://uncutmaza.cc"
    private val rootUrl = "$baseUrl/"
    private val tagUrl = "$baseUrl/tag/2026-hindi-sex-video"
    private val detailUrl =
        "$baseUrl/cute-college-teenager-fucked-2026-niksindian-uncut-porn-video"

    private class InMemoryStorage : ImportedPageStorage {
        val data = mutableMapOf<String, String>()
        override fun keys(): Set<String> = data.keys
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

    private fun fixture(name: String): String =
        CrestUncutmazaWebViewTest::class.java.getResourceAsStream("/fixtures/$name")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Missing fixture: $name")

    private fun readiness(
        url: String,
        loopVideoCards: Int = 20,
        cardCount: Int = 0,
        linkedCardCandidates: Int = 0,
        listingHeading: Boolean = false,
        hasDetailTitle: Boolean = false,
        readyState: String = "complete",
        challengeDetected: Boolean = false
    ) = WebViewReadiness(
        url = url,
        title = "UncutMaza",
        readyState = readyState,
        bodyTextLength = 200,
        cardCount = cardCount,
        hasDetailTitle = hasDetailTitle,
        videoCount = 0,
        bodyTextSample = "Latest videos",
        challengeDetected = challengeDetected,
        linkedCardCandidates = linkedCardCandidates,
        listingHeading = listingHeading,
        loopVideoCards = loopVideoCards
    )

    private fun probe(
        url: String,
        html: String,
        readyState: String = "complete",
        hasDetailTitle: Boolean = false,
        loopVideoCards: Int = 0
    ) = WebViewPageProbe(
        url = url,
        title = "UncutMaza",
        readyState = readyState,
        html = html,
        bodyTextLength = 300,
        cardCount = 0,
        hasDetailTitle = hasDetailTitle,
        videoCount = 0,
        bodyTextSample = "Latest videos",
        linkedCardCandidates = 0,
        listingHeading = false,
        loopVideoCards = loopVideoCards
    )

    @Test
    fun listingSectionPathRecognizesRootRegisteredSectionsAndPagedListingsOnly() {
        assertEquals("/", CrestHomepage.listingSectionPath(rootUrl))
        assertEquals("/", CrestHomepage.listingSectionPath("https://www.uncutmaza.cc"))
        assertEquals("/", CrestHomepage.listingSectionPath("$baseUrl/page/2"))
        assertEquals("/", CrestHomepage.listingSectionPath("https://www.uncutmaza.cc/page/2/"))
        CrestHomepage.SECTIONS.filter { it.path != "/" }.forEach { section ->
            assertEquals(section.path, CrestHomepage.listingSectionPath("$baseUrl${section.path}"))
            assertEquals(
                section.path,
                CrestHomepage.listingSectionPath("$baseUrl${section.path}/page/3")
            )
            assertEquals(
                section.path,
                CrestHomepage.listingSectionPath("$baseUrl${section.path}/")
            )
        }

        // Page 1 is not a paged listing URL; search, detail, unregistered, foreign, and
        // non-HTTPS URLs are never listing pages.
        assertNull(CrestHomepage.listingSectionPath("$baseUrl/page/1"))
        assertNull(CrestHomepage.listingSectionPath("$tagUrl/page/1"))
        assertNull(CrestHomepage.listingSectionPath("$baseUrl/page/0"))
        assertNull(CrestHomepage.listingSectionPath("$tagUrl/page/abc"))
        assertNull(CrestHomepage.listingSectionPath("$baseUrl/?s=avatar"))
        assertNull(CrestHomepage.listingSectionPath(detailUrl))
        assertNull(CrestHomepage.listingSectionPath("$baseUrl/category/not-registered"))
        assertNull(CrestHomepage.listingSectionPath("$baseUrl/category/porn-web-series/page/2?x=1"))
        assertNull(CrestHomepage.listingSectionPath("http://uncutmaza.cc/"))
        assertNull(CrestHomepage.listingSectionPath("https://example.com/category/porn-web-series"))
        assertNull(CrestHomepage.listingSectionPath(null))

        // listingSectionPath uses the same base-origin rules as sectionPathForUrl.
        assertEquals(
            "/",
            CrestHomepage.listingSectionPath("http://127.0.0.1:8080/page/2", "http://127.0.0.1:8080")
        )
        assertNull(CrestHomepage.listingSectionPath("http://127.0.0.1:8080/page/2"))
    }

    @Test
    fun detectorAutoImportsStableSectionAndPagedListingsButNeverSearchOrDetail() {
        val detector = HomepageAutoImportDetector()

        // Registered tag/category sections use the loop-video card count and need two
        // consecutive equal observations to capture, even without a listing heading.
        assertFalse(detector.observe(readiness(url = tagUrl)).shouldCapture)
        val tagConfirmed = detector.observe(readiness(url = tagUrl))
        assertEquals(HomepageAutoImportState.HOMEPAGE_LISTING_DETECTED, tagConfirmed.state)
        assertEquals(20, tagConfirmed.cardCount)
        assertTrue(tagConfirmed.shouldCapture)

        // A different card count resets confirmation.
        detector.reset()
        assertFalse(detector.observe(readiness(url = "$tagUrl/page/2", loopVideoCards = 18)).shouldCapture)
        assertFalse(detector.observe(readiness(url = "$tagUrl/page/2", loopVideoCards = 20)).shouldCapture)
        assertTrue(detector.observe(readiness(url = "$tagUrl/page/2", loopVideoCards = 20)).shouldCapture)

        // Root page/2 listings and category sections are accepted too.
        detector.reset()
        assertFalse(detector.observe(readiness(url = "$baseUrl/page/2")).shouldCapture)
        assertTrue(detector.observe(readiness(url = "$baseUrl/page/2")).shouldCapture)
        detector.reset()
        val categoryUrl = "$baseUrl/category/niks-indian-porn"
        assertFalse(detector.observe(readiness(url = categoryUrl)).shouldCapture)
        assertTrue(detector.observe(readiness(url = categoryUrl)).shouldCapture)

        // Search results and detail pages (even with cards) never qualify and reset.
        detector.reset()
        assertFalse(detector.observe(readiness(url = rootUrl)).shouldCapture)
        val search = detector.observe(readiness(url = "$baseUrl/?s=avatar"))
        assertEquals(HomepageAutoImportState.WEBSITE_BROWSING, search.state)
        assertFalse("Search page must reset pending stability", detector.observe(readiness(url = rootUrl)).shouldCapture)
        assertTrue(detector.observe(readiness(url = rootUrl)).shouldCapture)

        detector.reset()
        assertEquals(
            HomepageAutoImportState.WEBSITE_BROWSING,
            detector.observe(readiness(url = detailUrl)).state
        )
        assertEquals(
            HomepageAutoImportState.WEBSITE_BROWSING,
            detector.observe(readiness(url = "$baseUrl/category/not-registered")).state
        )
        assertEquals(
            HomepageAutoImportState.WEBSITE_BROWSING,
            detector.observe(readiness(url = rootUrl, hasDetailTitle = true)).state
        )

        // Challenge pages remain verification-required on any listing URL.
        detector.reset()
        assertEquals(
            HomepageAutoImportState.VERIFICATION_REQUIRED,
            detector.observe(readiness(url = tagUrl, challengeDetected = true)).state
        )
    }

    @Test
    fun captureValidationAcceptsRealUncutmazaListingsAndRejectsNonListingPages() {
        val homeHtml = fixture("home.html")
        val tagHtml = fixture("tag-page.html")

        val root = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = rootUrl, html = homeHtml, loopVideoCards = 20)
        )
        assertTrue(root is HomepageCaptureCheck.Accepted)
        root as HomepageCaptureCheck.Accepted
        assertEquals(rootUrl, root.url)
        assertEquals(20, root.cardCount)
        assertEquals(ImportedPagesStore.contentHash(homeHtml), root.contentHash)

        val tag = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = tagUrl, html = tagHtml, loopVideoCards = 20)
        )
        assertTrue(tag is HomepageCaptureCheck.Accepted)
        assertEquals(tagUrl, (tag as HomepageCaptureCheck.Accepted).url)
        assertEquals(20, tag.cardCount)

        val paged = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = "$tagUrl/page/2", html = tagHtml)
        )
        assertTrue(paged is HomepageCaptureCheck.Accepted)
        assertEquals("$tagUrl/page/2", (paged as HomepageCaptureCheck.Accepted).url)
        assertEquals(20, paged.cardCount)

        val detail = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = detailUrl, html = fixture("detail.html"), hasDetailTitle = true)
        )
        assertTrue(detail is HomepageCaptureCheck.Rejected)
        detail as HomepageCaptureCheck.Rejected
        assertEquals(HomepageAutoImportState.IMPORT_FAILED, detail.state)
        assertTrue(detail.reason.contains("h1.entry-title"))

        val search = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = "$baseUrl/?s=bhabhi", html = homeHtml)
        )
        assertTrue(search is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.IMPORT_FAILED,
            (search as HomepageCaptureCheck.Rejected).state
        )

        val unregistered = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = "$baseUrl/category/not-registered", html = homeHtml)
        )
        assertTrue(unregistered is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.IMPORT_FAILED,
            (unregistered as HomepageCaptureCheck.Rejected).state
        )

        val foreign = CrestHomepageAutoImport.checkCapturedHomepage(
            probe(url = "https://example.com/", html = homeHtml)
        )
        assertTrue(foreign is HomepageCaptureCheck.Rejected)
        assertEquals(
            HomepageAutoImportState.IMPORT_FAILED,
            (foreign as HomepageCaptureCheck.Rejected).state
        )
    }

    @Test
    fun storeClassifiesUncutmazaListingSearchDetailAndPagedSnapshots() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 10_000L })
        val homeHtml = fixture("home.html")
        val tagHtml = fixture("tag-page.html")
        val detailHtml = fixture("detail.html")

        val tag = store.save(tagUrl, tagHtml)
        assertTrue(tag is ImportSaveResult.Success)
        tag as ImportSaveResult.Success
        assertTrue(tag.changed)
        assertEquals(tagUrl, tag.snapshot.url)
        assertEquals(ImportedPageType.LISTING, tag.snapshot.pageType)
        assertEquals(20, tag.snapshot.cardCount)
        assertNotNull(store.find(tagUrl))
        assertEquals(tag.snapshot.html, store.find(tagUrl)?.html)

        val paged = store.save("$tagUrl/page/2", tagHtml)
        assertTrue(paged is ImportSaveResult.Success)
        paged as ImportSaveResult.Success
        assertEquals("$tagUrl/page/2", paged.snapshot.url)
        assertEquals(ImportedPageType.LISTING, paged.snapshot.pageType)
        assertEquals(20, paged.snapshot.cardCount)

        // Only the root key backs findHomepage(); section snapshots never substitute.
        assertTrue(store.findHomepage() is HomepageSnapshotLookup.Missing)
        val root = store.save(rootUrl, homeHtml)
        assertTrue(root is ImportSaveResult.Success)
        root as ImportSaveResult.Success
        assertEquals(ImportedPageType.LISTING, root.snapshot.pageType)
        assertEquals(20, root.snapshot.cardCount)
        assertTrue(store.findHomepage() is HomepageSnapshotLookup.Found)

        val search = store.save("$baseUrl/?s=bhabhi", homeHtml)
        assertTrue(search is ImportSaveResult.Success)
        search as ImportSaveResult.Success
        assertEquals(ImportedPageType.SEARCH, search.snapshot.pageType)
        assertEquals(20, search.snapshot.cardCount)

        val detail = store.save(detailUrl, detailHtml)
        assertTrue(detail is ImportSaveResult.Success)
        detail as ImportSaveResult.Success
        assertEquals(ImportedPageType.DETAIL, detail.snapshot.pageType)
        assertEquals(0, detail.snapshot.cardCount)

        // Real listing HTML is not an empty skeleton; a bare document still is.
        assertFalse(ImportedPagesStore.isEmptyDocumentSkeleton(homeHtml))
        assertFalse(ImportedPagesStore.isEmptyDocumentSkeleton(tagHtml))
        assertTrue(ImportedPagesStore.isEmptyDocumentSkeleton("<html><head></head><body></body></html>"))

        // Refresh eligibility accepts root/section/page-N listings with cards only.
        assertTrue(CrestHomepageAutoImport.isAcceptedHomepageSnapshot(root.snapshot))
        assertTrue(CrestHomepageAutoImport.isAcceptedHomepageSnapshot(tag.snapshot))
        assertTrue(CrestHomepageAutoImport.isAcceptedHomepageSnapshot(paged.snapshot))
        assertFalse(CrestHomepageAutoImport.isAcceptedHomepageSnapshot(detail.snapshot))
        assertFalse(CrestHomepageAutoImport.isAcceptedHomepageSnapshot(search.snapshot))
        assertFalse(
            CrestHomepageAutoImport.isAcceptedHomepageSnapshot(tag.snapshot.copy(cardCount = 0))
        )
    }

    @Test
    fun readinessDiagnosticsAndScriptsExposeUncutmazaCardCounterSafely() {
        // Lightweight scripts report the Uncutmaza card count without serializing HTML
        // or touching cookies/storage.
        listOf(
            CrestImportReadiness.READINESS_SCRIPT,
            CrestImportReadiness.PROBE_SCRIPT,
            CrestHomepageAutoImport.READINESS_SCRIPT
        ).forEach { script ->
            assertTrue(script.contains(".videos-list article.loop-video"))
            assertTrue(script.contains("loopVideoCards"))
            assertFalse(script.contains("cookie", ignoreCase = true))
            assertFalse(script.contains("localStorage", ignoreCase = true))
        }
        assertFalse(CrestImportReadiness.READINESS_SCRIPT.contains("outerHTML"))
        assertFalse(CrestHomepageAutoImport.READINESS_SCRIPT.contains("outerHTML"))

        // Real listing pages are ready as soon as loop-video cards exist, with or without
        // a listing heading, even while interactive.
        val tagReady = CrestImportReadiness.checkLightweight(
            readiness(url = tagUrl, loopVideoCards = 20, readyState = "interactive")
        )
        assertEquals(CrestImportReadiness.Readiness.READY, tagReady)
        assertEquals(
            CrestImportReadiness.Readiness.WAIT,
            CrestImportReadiness.checkLightweight(
                readiness(url = tagUrl, loopVideoCards = 20, readyState = "loading")
            )
        )
        assertTrue(
            CrestImportReadiness.isReadyForImport(
                probe(url = tagUrl, html = fixture("tag-page.html"), loopVideoCards = 20)
            )
        )
        // Uncutmaza cards take precedence over other counters in the effective count.
        assertEquals(
            20,
            readiness(url = tagUrl, loopVideoCards = 20, cardCount = 3, linkedCardCandidates = 9)
                .effectiveCardCount
        )

        val mapper = ObjectMapper()
        val decodedReadiness = CrestJavascriptResult.decodeReadiness(
            mapper.writeValueAsString(
                mapOf(
                    "url" to tagUrl,
                    "title" to "UncutMaza",
                    "readyState" to "complete",
                    "bodyTextLength" to 100,
                    "cardCount" to 0,
                    "loopVideoCards" to 20,
                    "hasDetailTitle" to false,
                    "videoCount" to 0,
                    "bodyTextSample" to "Latest"
                )
            )
        )
        assertNotNull(decodedReadiness)
        assertEquals(20, decodedReadiness!!.loopVideoCards)
        assertEquals(20, decodedReadiness.effectiveCardCount)

        val decodedProbe = CrestJavascriptResult.decodeProbe(
            mapper.writeValueAsString(
                mapOf(
                    "url" to tagUrl,
                    "title" to "UncutMaza",
                    "readyState" to "complete",
                    "html" to fixture("tag-page.html"),
                    "bodyTextLength" to 100,
                    "cardCount" to 0,
                    "loopVideoCards" to 20,
                    "hasDetailTitle" to false,
                    "videoCount" to 0,
                    "bodyTextSample" to "Latest"
                )
            )
        )
        assertNotNull(decodedProbe)
        assertEquals(20, decodedProbe!!.loopVideoCards)

        // Diagnostics script and report include the Uncutmaza counter.
        val diagScript = CrestImportDiagnostics.SCRIPT
        assertTrue(diagScript.contains(".videos-list article.loop-video"))
        assertTrue(diagScript.contains("loopVideoCards"))
        assertFalse(diagScript.contains("documentElement"))
        assertFalse(diagScript.contains("cookie", ignoreCase = true))
        val diagnostics = CrestImportDiagnostics.decode(
            mapper.writeValueAsString(
                mapOf(
                    "url" to rootUrl,
                    "title" to "UncutMaza",
                    "readyState" to "complete",
                    "bodyTextLength" to 900,
                    "dataTitleAnchors" to 0,
                    "anchors" to 100,
                    "anchorsWithImages" to 20,
                    "images" to 30,
                    "imagesWithNaturalWidth" to 20,
                    "imagesWithCurrentSrc" to 20,
                    "videoElements" to 0,
                    "latestVideosElements" to 1,
                    "hasDetailTitle" to false,
                    "videoCardClassElements" to 20,
                    "detailLikeAnchors" to 20,
                    "thumbnailLinks" to 20,
                    "listingCandidates" to 20,
                    "loopVideoCards" to 20,
                    "candidates" to emptyList<Any>()
                )
            )
        )
        assertNotNull(diagnostics)
        assertEquals(20, diagnostics!!.loopVideoCards)
        val report = CrestImportDiagnostics.failureReport(diagnostics, 0, "Import rejected: test.")
        assertTrue(report.contains(".videos-list article.loop-video=20"))
        assertEquals(20, diagnostics.loopVideoCards)
    }
}
