package com.crest

import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the v4.6 shared listing-card detection strategy, structural
 * fallback filtering, homepage validation, readiness, and import diagnostics.
 *
 * Primary `a[data-title]` fixtures use the previously confirmed site card markup.
 * Structural linked-thumbnail fixtures are GENERIC structural evidence used to verify
 * the conservative fallback and filtering rules; they are not claimed to be observed
 * UncutMaza markup. The real rendered DOM is reported by the diagnostic probe.
 */
class CrestListingCardsV46Test {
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

    private class RecordingTransport(
        private val requested: MutableList<String>,
        private val respond: (String) -> HttpResponseSnapshot
    ) : CrestHttpTransport {
        override suspend fun get(
            url: String,
            headers: Map<String, String>,
            timeoutSeconds: Int,
            allowRedirects: Boolean
        ): HttpResponseSnapshot {
            requested.add(url)
            return respond(url)
        }
    }

    private fun primaryListingHtml(
        cards: List<Triple<String, String, String>> = listOf(
            Triple("/movie/one", "Movie One 1080p", "/thumb1.jpg"),
            Triple("/movie/two", "Movie Two 720p", "/thumb2.jpg")
        ),
        title: String = "UncutMaza Home"
    ): String {
        val body = cards.joinToString("\n") { (href, cardTitle, thumb) ->
            """
            <a href="$href" data-title="$cardTitle">
              <img class="video-main-thumb" src="data:image/svg+xml,x" data-lazy-src="$thumb">
              <span class="hd-video">HD</span>
              <span class="duration">1:42:00</span>
              <span class="views">1.2K</span>
              <span class="rating-bar"><span>7.5</span></span>
            </a>
            """.trimIndent()
        }
        return "<html><head><title>$title</title></head><body><main>$body</main></body></html>"
    }

    /**
     * Generic structural fixture: linked thumbnail cards inside a listing heading. Used
     * only to exercise the filtered structural fallback, not as observed site markup.
     */
    private fun structuralListingHtml(
        cards: List<Pair<String, String>> = listOf(
            "/movie/one" to "Movie One 1080p",
            "/movie/two" to "Movie Two 720p"
        ),
        heading: String? = "Latest videos",
        extra: String = ""
    ): String {
        val headingHtml = if (heading == null) {
            ""
        } else {
            """<h2 class="section-title">$heading</h2>"""
        }
        val body = cards.joinToString("\n") { (href, title) ->
            """
            <article class="video-card">
              <a href="$href"><img src="/thumb.jpg" alt="$title"></a>
            </article>
            """.trimIndent()
        }
        return "<html><head><title>UncutMaza</title></head><body><main>" +
            headingHtml + extra + body + "</main></body></html>"
    }

    private fun detailHtml(title: String): String = """
        <html><head><title>Detail - UncutMaza</title></head><body>
          <h1 class="entry-title">$title</h1>
          <video><source src="https://cdn.example.com/movie-1080p.mp4"></video>
        </body></html>
    """.trimIndent()

    // ---------- Primary confirmed markup ----------

    @Test
    fun primaryCards_preserveConfirmedMarkupAndDedupe_andParserMatchesDetection() {
        val html = primaryListingHtml(
            cards = listOf(
                Triple("/movie/one", "Movie One 1080p", "/thumb1.jpg"),
                Triple("/movie/one", "Movie One Duplicate", "/thumb1.jpg"),
                Triple("/movie/two", "Movie Two 720p", "/thumb2.jpg")
            )
        )
        val document = Jsoup.parse(html, rootUrl)
        val detection = CrestListingCards.detect(document, rootUrl)
        assertEquals(3, detection.primaryCardCount)
        assertEquals(2, detection.validCardCount)
        assertTrue(detection.reason.isEmpty())

        val first = detection.items[0]
        assertEquals("Movie One", first.title)
        assertEquals("$baseUrl/movie/one", first.url)
        assertEquals("$baseUrl/thumb1.jpg", first.posterUrl)
        assertEquals("1:42:00", first.duration)
        assertEquals("1.2K", first.views)
        assertEquals("7.5", first.rating)
        assertTrue(first.isHd)
        assertEquals(VideoQuality.Q1080, first.quality)
        assertEquals(VideoQuality.Q720, detection.items[1].quality)

        // The parser uses the same strategy and produces the same items and count.
        val parsed = CrestParser.parseListingHtml(html, rootUrl)
        assertEquals(2, parsed.size)
        assertEquals(detection.items.map { it.url to it.title }, parsed.map { it.url to it.title })

        // The store accepts the confirmed markup and stores the detected card count.
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 1L })
        val saved = store.save(rootUrl, html)
        assertTrue(saved is ImportSaveResult.Success)
        saved as ImportSaveResult.Success
        assertEquals(ImportedPageType.LISTING, saved.snapshot.pageType)
        assertEquals(detection.validCardCount, saved.snapshot.cardCount)
        assertEquals(2, saved.snapshot.cardCount)
    }

    // ---------- Structural fallback acceptance and filtering ----------

    @Test
    fun structuralFallback_acceptsLinkedThumbnailCardsOnlyWithValidTitleImageAndUrl() {
        val html = structuralListingHtml()
        val document = Jsoup.parse(html, rootUrl)
        val detection = CrestListingCards.detect(document, rootUrl)
        assertEquals(0, detection.primaryCardCount)
        assertEquals(2, detection.candidateAnchors)
        assertEquals(2, detection.candidateThumbnailLinks)
        assertEquals(2, detection.validCardCount)
        assertEquals(listOf("Movie One", "Movie Two"), detection.items.map { it.title })
        assertEquals(
            listOf("$baseUrl/movie/one", "$baseUrl/movie/two"),
            detection.items.map { it.url }
        )
        assertEquals("$baseUrl/thumb.jpg", detection.items[0].posterUrl)
        assertEquals(VideoQuality.Q1080, detection.items[0].quality)
        assertEquals(VideoQuality.Q720, detection.items[1].quality)

        // Parser and store agree on the structural cards when the heading is present.
        assertEquals(2, CrestParser.parseListingHtml(html, rootUrl).size)
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 1L })
        val saved = store.save(rootUrl, html)
        assertTrue(saved is ImportSaveResult.Success)
        assertEquals(2, (saved as ImportSaveResult.Success).snapshot.cardCount)
        assertEquals(ImportedPageType.LISTING, saved.snapshot.pageType)

        // A single stray/broken a[data-title] link cannot hide genuine structural cards.
        val mixedHtml = "<html><head><title>UncutMaza</title></head><body><main>" +
            "<h2 class=\"section-title\">Latest videos</h2>" +
            "<a data-title=\"Broken\" href=\"javascript:void(0)\"></a>" +
            "<article class=\"video-card\"><a href=\"/movie/one\">" +
            "<img src=\"/thumb.jpg\" alt=\"Movie One 1080p\"></a></article>" +
            "</main></body></html>"
        val mixed = CrestListingCards.detect(Jsoup.parse(mixedHtml, rootUrl), rootUrl)
        assertEquals(1, mixed.primaryCardCount)
        assertEquals(1, mixed.validCardCount)
        assertTrue(mixed.usedStructuralFallback)
        assertEquals("Movie One", mixed.items.single().title)
        assertEquals(1, CrestParser.parseListingHtml(mixedHtml, rootUrl).size)
    }

    @Test
    fun structuralFallback_rejectsPlaceholdersNavLogosAdsEmptyTitlesAndInvalidUrls() {
        val html = """
            <html><head><title>UncutMaza</title></head><body>
              <header class="site-header">
                <a class="logo" href="/movie/from-logo"><img src="/logo.png" alt="Logo"></a>
              </header>
              <nav class="main-menu">
                <a href="/movie/from-nav"><img src="/nav.jpg" alt="Movie Nav 1080p"></a>
              </nav>
              <aside class="sidebar">
                <a href="/movie/from-sidebar"><img src="/side.jpg" alt="Movie Side 720p"></a>
              </aside>
              <div class="advert sponsor-box">
                <a href="/movie/from-ad"><img src="/ad.jpg" alt="Movie Ad 1080p"></a>
              </div>
              <main>
                <h2>Latest videos</h2>
                <!-- data URL placeholder -->
                <article class="video-card">
                  <a href="/movie/data-placeholder"><img src="data:image/png;base64,AAAA" alt="Movie Data 1080p"></a>
                </article>
                <!-- SVG placeholder -->
                <article class="video-card">
                  <a href="/movie/svg-placeholder"><img src="/placeholder.svg" alt="Movie Svg 1080p"></a>
                </article>
                <!-- repo-style: no image, only a link -->
                <article class="video-card">
                  <a href="/movie/no-image">Movie No Image 1080p</a>
                </article>
                <!-- empty / generic title -->
                <article class="video-card">
                  <a href="/movie/empty-title"><img src="/thumb.jpg" alt="thumbnail"></a>
                </article>
                <!-- javascript link -->
                <article class="video-card">
                  <a href="javascript:void(0)"><img src="/thumb.jpg" alt="Movie Js 1080p"></a>
                </article>
                <!-- external host -->
                <article class="video-card">
                  <a href="https://example.com/movie/ext"><img src="/thumb.jpg" alt="Movie Ext 1080p"></a>
                </article>
                <!-- non-https -->
                <article class="video-card">
                  <a href="http://uncutmaza.cc/movie/insecure"><img src="/thumb.jpg" alt="Movie Http 1080p"></a>
                </article>
                <!-- root, search, taxonomy, media, pagination links -->
                <article class="video-card">
                  <a href="/"><img src="/thumb.jpg" alt="Movie Root 1080p"></a>
                </article>
                <article class="video-card">
                  <a href="/?s=avatar"><img src="/thumb.jpg" alt="Movie Search 1080p"></a>
                </article>
                <article class="video-card">
                  <a href="/category/action"><img src="/thumb.jpg" alt="Movie Category 1080p"></a>
                </article>
                <article class="video-card">
                  <a href="/poster.jpg"><img src="/thumb.jpg" alt="Movie Media 1080p"></a>
                </article>
                <article class="video-card">
                  <a href="/page/2"><img src="/thumb.jpg" alt="Movie Paged 1080p"></a>
                </article>
                <!-- duplicates -->
                <article class="video-card">
                  <a href="/movie/valid"><img src="/thumb.jpg" alt="Movie Valid 1080p"></a>
                </article>
                <article class="video-card">
                  <a href="/movie/valid"><img src="/other.jpg" alt="Movie Valid Duplicate 720p"></a>
                </article>
              </main>
              <footer class="footer">
                <a href="/movie/from-footer"><img src="/foot.jpg" alt="Movie Footer 1080p"></a>
              </footer>
            </body></html>
        """.trimIndent()
        val document = Jsoup.parse(html, rootUrl)
        val detection = CrestListingCards.detect(document, rootUrl)
        assertEquals(0, detection.primaryCardCount)
        assertEquals("Only the genuine linked card survives", 1, detection.validCardCount)
        val item = detection.items.single()
        assertEquals("Movie Valid", item.title)
        assertEquals("$baseUrl/movie/valid", item.url)
        assertEquals("$baseUrl/thumb.jpg", item.posterUrl)
        assertEquals(VideoQuality.Q1080, item.quality)

        // Parser is consistent with detection.
        val parsed = CrestParser.parseListingHtml(html, rootUrl)
        assertEquals(1, parsed.size)
        assertEquals("$baseUrl/movie/valid", parsed.single().url)

        // No candidate anchors are counted inside excluded contexts; the remaining
        // detail-like anchors are counted as candidates but filtered by image/title.
        assertTrue(detection.candidateAnchors in 1..12)
        assertTrue(detection.candidateThumbnailLinks <= detection.candidateAnchors)
    }

    @Test
    fun structuralFallback_headingAloneIsNotEnough_andRootRequiresHeading() {
        val headingOnly = "<html><head><title>UncutMaza</title></head><body>" +
            "<h2>Latest videos</h2><p>Loading…</p></body></html>"
        val headingDoc = Jsoup.parse(headingOnly, rootUrl)
        assertTrue(CrestListingCards.hasListingHeading(headingDoc))
        val headingDetection = CrestListingCards.detect(headingDoc, rootUrl)
        assertEquals(0, headingDetection.validCardCount)
        assertTrue(headingDetection.candidateAnchors == 0)
        assertTrue(headingDetection.reason.isNotEmpty())

        val store = ImportedPagesStore(InMemoryStorage(), clock = { 1L })
        assertTrue(store.save(rootUrl, headingOnly) is ImportSaveResult.Rejected)

        // Cards on root without a recognizable listing heading are rejected even though
        // the structural fallback parser itself can see them.
        val noHeading = structuralListingHtml(heading = null)
        assertFalse(CrestListingCards.hasListingHeading(Jsoup.parse(noHeading, rootUrl)))
        val rejected = store.save(rootUrl, noHeading)
        assertTrue(rejected is ImportSaveResult.Rejected)
        val message = (rejected as ImportSaveResult.Rejected).message
        assertTrue(message.contains("listing heading"))
        assertTrue(message.contains("Candidate anchors found: 2"))
        assertTrue(message.contains("Valid cards: 2") || message.contains("valid cards: 2"))
        // A failed root structural import must never create a homepage snapshot.
        assertTrue(store.findHomepage() is HomepageSnapshotLookup.Missing)
    }

    // ---------- Homepage / detail / search classification ----------

    @Test
    fun classification_preservesDetailSearchAndHomepageRules() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 2L })

        // Root with detail heading is rejected even when cards are present.
        val rootDetail = store.save(
            rootUrl,
            "<html><head><title>Detail</title></head><body>" +
                "<h1 class=\"entry-title\">Movie Detail 1080p</h1>" +
                "<a href=\"/movie/one\" data-title=\"Other Movie 1080p\"></a></body></html>"
        )
        assertTrue(rootDetail is ImportSaveResult.Rejected)
        assertTrue((rootDetail as ImportSaveResult.Rejected).message.contains("h1.entry-title"))

        // Non-root detail with recommendations stays DETAIL with zero stored cards.
        val detail = store.save(
            "$baseUrl/movie/sample",
            "<html><head><title>Detail</title></head><body>" +
                "<h1 class=\"entry-title\">Sample Movie 1080p</h1>" +
                "<a href=\"/other\" data-title=\"Recommended 720p\"></a></body></html>"
        )
        assertTrue(detail is ImportSaveResult.Success)
        assertEquals(ImportedPageType.DETAIL, (detail as ImportSaveResult.Success).snapshot.pageType)
        assertEquals(0, detail.snapshot.cardCount)

        // Search with structural linked cards is classified SEARCH with the actual count.
        val searchHtml = structuralListingHtml(
            cards = listOf("/movie/avatar" to "Avatar 1080p"),
            heading = null
        )
        val search = store.save("$baseUrl/?s=avatar", searchHtml)
        assertTrue(search is ImportSaveResult.Success)
        assertEquals(ImportedPageType.SEARCH, (search as ImportSaveResult.Success).snapshot.pageType)
        assertEquals(1, search.snapshot.cardCount)

        // Search with no results keeps the no-results rejection message.
        val noResults = store.save(
            "$baseUrl/?s=missing",
            "<html><head><title>Search</title></head><body><p>Nothing found. 0 results</p></body></html>"
        )
        assertTrue(noResults is ImportSaveResult.Rejected)
        assertTrue((noResults as ImportSaveResult.Rejected).message.contains("shows no results"))

        // Search with cards that cannot be parsed keeps the legacy diagnostic substring.
        val unparseable = store.save(
            "$baseUrl/?s=broken",
            "<html><head><title>Search</title></head><body>" +
                "<a data-title=\"Missing Link 1080p\"></a></body></html>"
        )
        assertTrue(unparseable is ImportSaveResult.Rejected)
        assertTrue((unparseable as ImportSaveResult.Rejected).message.contains("none could be parsed"))

        // Detail and search snapshots never replace the root homepage snapshot.
        assertTrue(store.findHomepage() is HomepageSnapshotLookup.Missing)
    }

    // ---------- End-to-end homepage flow ----------

    @Test
    fun structuralHomepage_flowsThroughStoreLookupDataSourceMappingToHomePageResponse() = runBlocking {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50_000L })
        val html = structuralListingHtml(
            cards = listOf(
                "/movie/one" to "Download Movie One 1080p WEB-DL",
                "/movie/two" to "Movie Two 720p",
                "/movie/three" to "Movie Three 480p"
            )
        )
        val saved = store.save(rootUrl, html)
        assertTrue(saved is ImportSaveResult.Success)
        saved as ImportSaveResult.Success
        assertEquals(ImportedPageType.LISTING, saved.snapshot.pageType)
        val storedCount = saved.snapshot.cardCount
        assertEquals(3, storedCount)

        val lookup = store.findHomepage()
        assertTrue(lookup is HomepageSnapshotLookup.Found)
        val snapshot = (lookup as HomepageSnapshotLookup.Found).snapshot
        assertEquals(ImportedPageType.LISTING, snapshot.pageType)
        assertEquals(storedCount, snapshot.cardCount)

        val requested = mutableListOf<String>()
        val source = HtmlCrestDataSource(
            network = CrestNetwork(RecordingTransport(requested) { url ->
                HttpResponseSnapshot(url = url, statusCode = 500, body = "unexpected network call")
            }),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find,
            homepageLookupProvider = store::findHomepage
        )
        val result = source.fetchHomepage(1)
        assertTrue(result is CrestSourceResult.Success)
        val data = (result as CrestSourceResult.Success).data
        assertTrue("Imported homepage must not hit the network", requested.isEmpty())
        assertEquals(storedCount, data.size)

        // The exact mapping CrestProvider uses to build CloudStream HomePageResponse items.
        val mapped = CrestHomepage.mapHomepageItems(data, baseUrl)
        assertEquals(storedCount, mapped.size)
        assertEquals("Movie One", mapped[0].name)
        assertEquals("$baseUrl/movie/one", mapped[0].url)
        assertEquals("$baseUrl/thumb.jpg", mapped[0].posterUrl)
        assertEquals(VideoQuality.Q1080, mapped[0].quality)
        assertEquals(VideoQuality.Q720, mapped[1].quality)
        assertEquals(VideoQuality.Q480, mapped[2].quality)
        // Non-empty homepage response invariant: every stored card becomes a mapped item.
        assertFalse(mapped.isEmpty())
    }

    // ---------- Readiness with structural candidates ----------

    @Test
    fun readiness_structuralHomepageRequiresHeadingAndTwoStableChecks() {
        fun readiness(
            cardCount: Int = 0,
            linkedCardCandidates: Int = 0,
            listingHeading: Boolean = false,
            readyState: String = "complete",
            url: String = rootUrl
        ) = WebViewReadiness(
            url = url,
            title = "UncutMaza",
            readyState = readyState,
            bodyTextLength = 200,
            cardCount = cardCount,
            hasDetailTitle = false,
            videoCount = 0,
            bodyTextSample = "Latest videos",
            challengeDetected = false,
            linkedCardCandidates = linkedCardCandidates,
            listingHeading = listingHeading
        )

        // Heading alone is not enough.
        assertEquals(
            CrestImportReadiness.Readiness.WAIT,
            CrestImportReadiness.checkLightweight(readiness(listingHeading = true))
        )
        // Structural candidates on root without a heading wait.
        assertEquals(
            CrestImportReadiness.Readiness.WAIT,
            CrestImportReadiness.checkLightweight(readiness(linkedCardCandidates = 1))
        )
        // Structural candidates with heading on root are accepted as soon as interactive.
        assertEquals(
            CrestImportReadiness.Readiness.READY,
            CrestImportReadiness.checkLightweight(
                readiness(linkedCardCandidates = 1, listingHeading = true, readyState = "interactive")
            )
        )
        assertEquals(1, readiness(linkedCardCandidates = 1, listingHeading = true).effectiveCardCount)
        // Primary cards keep working without the heading flag (backwards compatible).
        assertEquals(
            CrestImportReadiness.Readiness.READY,
            CrestImportReadiness.checkLightweight(readiness(cardCount = 2))
        )

        // Auto-import detector: heading-less structural candidates do not qualify; with a
        // heading, two consecutive equal counts confirm capture (a single card is enough).
        val detector = HomepageAutoImportDetector()
        assertFalse(
            detector.observe(readiness(linkedCardCandidates = 1, listingHeading = false)).shouldCapture
        )
        assertEquals(
            HomepageAutoImportState.NO_VIDEO_CARDS_DETECTED,
            detector.observe(readiness(linkedCardCandidates = 1, listingHeading = false)).state
        )
        val nonRoot = detector.observe(
            readiness(linkedCardCandidates = 1, listingHeading = true, url = "$baseUrl/movie/one")
        )
        assertEquals(HomepageAutoImportState.WEBSITE_BROWSING, nonRoot.state)
        detector.reset()
        val first = detector.observe(readiness(linkedCardCandidates = 1, listingHeading = true))
        assertEquals(HomepageAutoImportState.HOMEPAGE_LISTING_DETECTED, first.state)
        assertEquals(1, first.cardCount)
        assertFalse(first.shouldCapture)
        val second = detector.observe(readiness(linkedCardCandidates = 1, listingHeading = true))
        assertTrue(second.shouldCapture)
        assertEquals(1, second.cardCount)

        // Full probe readiness mirrors the same heading requirement.
        fun probe(linked: Int, heading: Boolean) = WebViewPageProbe(
            url = rootUrl,
            title = "UncutMaza",
            readyState = "interactive",
            html = if (linked > 0) structuralListingHtml() else "<html><body><h2>Latest videos</h2></body></html>",
            bodyTextLength = 200,
            cardCount = 0,
            hasDetailTitle = false,
            videoCount = 0,
            bodyTextSample = "Latest videos",
            linkedCardCandidates = linked,
            listingHeading = heading
        )
        assertFalse(CrestImportReadiness.isReadyForImportIncludingEarly(probe(2, false)))
        assertTrue(CrestImportReadiness.isReadyForImportIncludingEarly(probe(2, true)))
        assertFalse(CrestImportReadiness.isReadyForImportIncludingEarly(probe(0, true)))

        // The lightweight script reports the structural counters and still never
        // serializes outerHTML or touches cookies/storage.
        val lightweight = CrestImportReadiness.READINESS_SCRIPT
        assertTrue(lightweight.contains("linkedCardCandidates"))
        assertTrue(lightweight.contains("listingHeading"))
        assertFalse(lightweight.contains("outerHTML"))
        assertFalse(lightweight.contains("cookie", ignoreCase = true))
        assertTrue(CrestImportReadiness.PROBE_SCRIPT.contains("linkedCardCandidates"))
        val autoLight = CrestHomepageAutoImport.READINESS_SCRIPT
        assertTrue(autoLight.contains("linkedCardCandidates"))
        assertTrue(autoLight.contains("listingHeading"))
        assertFalse(autoLight.contains("outerHTML"))
    }

    // ---------- Diagnostics ----------

    @Test
    fun diagnostics_decodesBoundedSamplesAndFailureReportIncludesCountsAndReason() {
        val mapper = ObjectMapper()
        val longFragment = "<article class=\"video-card\">" + "x".repeat(500) + "</article>"
        val samples = (1..6).map { index ->
            mapOf(
                "href" to "https://uncutmaza.cc/movie/$index",
                "dataTitle" to "Movie $index 1080p",
                "titleAttr" to "Movie $index",
                "imageSrc" to "/thumb$index.jpg",
                "imageCurrentSrc" to "https://uncutmaza.cc/thumb$index.jpg",
                "imageAlt" to "Movie $index",
                "imageParentClass" to "thumb-wrap",
                "parentChain" to "div.thumb-wrap>article.video-card",
                "cardAncestorClasses" to "a.card-link>article.video-card",
                "outerHtmlFragment" to longFragment
            )
        }
        val raw = mapper.writeValueAsString(
            mapOf(
                "url" to "https://uncutmaza.cc/",
                "title" to "UncutMaza",
                "readyState" to "complete",
                "bodyTextLength" to 9000,
                "dataTitleAnchors" to 0,
                "anchors" to 120,
                "anchorsWithImages" to 30,
                "images" to 40,
                "imagesWithNaturalWidth" to 25,
                "imagesWithCurrentSrc" to 20,
                "videoElements" to 0,
                "latestVideosElements" to 3,
                "hasDetailTitle" to false,
                "videoCardClassElements" to 24,
                "detailLikeAnchors" to 28,
                "thumbnailLinks" to 12,
                "listingCandidates" to 10,
                "candidates" to samples
            )
        )
        val diagnostics = CrestImportDiagnostics.decode(raw)
        assertNotNull(diagnostics)
        diagnostics!!
        assertEquals(120, diagnostics.anchors)
        assertEquals(0, diagnostics.dataTitleAnchors)
        assertEquals(30, diagnostics.anchorsWithImages)
        assertEquals(25, diagnostics.imagesWithNaturalWidth)
        assertEquals(20, diagnostics.imagesWithCurrentSrc)
        assertEquals(3, diagnostics.latestVideosElements)
        assertEquals(24, diagnostics.videoCardClassElements)
        assertEquals(28, diagnostics.detailLikeAnchors)
        assertEquals(12, diagnostics.thumbnailLinks)
        assertEquals(10, diagnostics.listingCandidates)
        assertEquals(CrestImportDiagnostics.MAX_SAMPLES, diagnostics.candidates.size)
        assertEquals(240, diagnostics.candidates[0].outerHtmlFragment.length)
        assertTrue(diagnostics.candidates[0].parentChain.contains("video-card"))

        val report = CrestImportDiagnostics.failureReport(
            diagnostics,
            validCardCount = 0,
            reason = "Import rejected: the homepage has no video listing cards."
        )
        assertTrue(report.contains("Candidate anchors found: 28"))
        assertTrue(report.contains("Candidate thumbnail links found: 12"))
        assertTrue(report.contains("Valid card count: 0"))
        assertTrue(report.contains("Import rejected: the homepage has no video listing cards."))
        assertTrue(report.contains("a[data-title]=0"))
        assertTrue(report.contains("'Latest videos' elements=3"))
        assertTrue(report.contains("Candidate 1"))
        assertTrue(report.contains("Candidate 3"))
        assertFalse("At most three candidate samples are shown", report.contains("Candidate 4"))
        assertFalse("Full document HTML is never included", report.contains("bodyTextLength"))

        // Null diagnostics and malformed payloads fail closed but still report counts.
        assertNull(CrestImportDiagnostics.decode("null"))
        assertNull(CrestImportDiagnostics.decode("\"<html></html>\""))
        assertNull(CrestImportDiagnostics.decode("not json"))
        val fallbackReport = CrestImportDiagnostics.failureReport(
            null,
            validCardCount = 0,
            reason = "Import rejected: no cards."
        )
        assertTrue(fallbackReport.contains("Candidate anchors found: n/a"))
        assertTrue(fallbackReport.contains("Valid card count: 0"))
        assertTrue(fallbackReport.contains("Import rejected: no cards."))
    }

    @Test
    fun diagnostics_scriptCollectsRequiredCountersWithoutSensitiveAccessOrFullDocumentHtml() {
        val script = CrestImportDiagnostics.SCRIPT
        assertTrue(script.contains("dataTitleAnchors"))
        assertTrue(script.contains("anchorsWithImages"))
        assertTrue(script.contains("imagesWithNaturalWidth"))
        assertTrue(script.contains("imagesWithCurrentSrc"))
        assertTrue(script.contains("latestVideosElements"))
        assertTrue(script.contains("hasDetailTitle"))
        assertTrue(script.contains("videoCardClassElements"))
        assertTrue(script.contains("detailLikeAnchors"))
        assertTrue(script.contains("thumbnailLinks"))
        assertTrue(script.contains("listingCandidates"))
        assertTrue(script.contains("cardAncestorClasses"))
        assertTrue(script.contains("outerHtmlFragment"))
        assertTrue(script.contains("'latest videos'"))
        assertFalse("Must never read documentElement.outerHTML", script.contains("documentElement"))
        assertFalse(script.contains("cookie", ignoreCase = true))
        assertFalse(script.contains("localStorage", ignoreCase = true))
        assertFalse(script.contains("cf_clearance"))
        assertFalse(script.contains("Authorization", ignoreCase = true))
        assertTrue(script.contains("slice(0,240)"))
        assertTrue(CrestImportDiagnostics.MAX_SAMPLES in 1..5)

        // Shipped Kotlin test guard: the dialog must reference the diagnostic script and
        // surface the diagnostic report when an import is rejected.
        val dialogSource = listOf(
            java.io.File("src/main/kotlin/com/crest/CrestWebsiteWebViewDialog.kt"),
            java.io.File("Crest/src/main/kotlin/com/crest/CrestWebsiteWebViewDialog.kt")
        ).firstOrNull { it.isFile }?.readText()
        assertNotNull(dialogSource)
        val text = dialogSource!!
        assertEquals(
            1,
            Regex("CrestImportDiagnostics\\.SCRIPT").findAll(text).count()
        )
        assertTrue(text.contains("CrestImportDiagnostics.failureReport("))
    }
}
