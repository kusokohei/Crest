package com.crest

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

/**
 * Deterministic regression tests for the v4.5 homepage snapshot path:
 * imported root homepage -> CrestParser -> CrestProvider mapping diagnostics.
 * No live HTTP requests are made.
 */
class CrestHomepageV45Test {
    private val baseUrl = "https://uncutmaza.cc"
    private val rootUrl = "https://uncutmaza.cc/"
    private val emptySkeleton = "<html><head></head><body></body></html>"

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

    private fun keyFor(canonicalUrl: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(canonicalUrl.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun listingHtml(
        cards: List<Pair<String, String>>,
        title: String = "UncutMaza Home"
    ): String {
        val body = cards.joinToString("\n") { (href, cardTitle) ->
            """
              <a href="$href" data-title="$cardTitle">
                <img class="video-main-thumb" src="data:image/svg+xml,x" data-lazy-src="/thumb.jpg">
                <span class="hd-video">HD</span>
              </a>
            """.trimIndent()
        }
        return "<html><head><title>$title</title></head><body><main>$body</main></body></html>"
    }

    private fun detailHtml(title: String): String = """
        <html>
          <head><title>Detail - UncutMaza</title><meta property="og:image" content="/poster.jpg"></head>
          <body>
            <h1 class="entry-title">$title</h1>
            <video class="js-fluid-player">
              <source src="https://cdn.example.com/movie-1080p.mp4" type="video/mp4" label="1080p">
            </video>
          </body>
        </html>
    """.trimIndent()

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

    private fun challengeTransport(requested: MutableList<String>) = RecordingTransport(requested) { url ->
        HttpResponseSnapshot(
            url = url,
            statusCode = 403,
            contentType = "text/html",
            body = "<html><body>blocked</body></html>",
            headers = mapOf("CF-Mitigated" to "challenge")
        )
    }

    private fun forbiddenNetwork(requested: MutableList<String>) = RecordingTransport(requested) { url ->
        HttpResponseSnapshot(url = url, statusCode = 200, body = "").also {
            requested.add("unexpected:$url")
        }
    }

    // ---------- Root normalization and homepage lookup ----------

    @Test
    fun rootUrlEquivalence_andDetailOrSearchNeverMatchHomepageRequest() {
        assertEquals(rootUrl, ImportedPagesStore.canonicalize(baseUrl))
        assertEquals(rootUrl, ImportedPagesStore.canonicalize(rootUrl))
        assertEquals(rootUrl, CrestHomepage.homepageUrl(baseUrl))

        // Both root forms (and equivalent canonical variants) are homepage requests.
        assertTrue(CrestHomepage.isHomepageRequestUrl(baseUrl))
        assertTrue(CrestHomepage.isHomepageRequestUrl(rootUrl))
        assertTrue(CrestHomepage.isHomepageRequestUrl("HTTPS://UNCUTMAZA.CC:443/"))
        assertTrue(CrestHomepage.isHomepageRequestUrl("https://www.uncutmaza.cc/"))
        assertTrue(CrestHomepage.isHomepageRequestUrl(null))
        assertTrue(CrestHomepage.isHomepageRequestUrl("   "))

        // Detail, search, paginated, and non-site URLs never match a homepage request.
        assertFalse(CrestHomepage.isHomepageRequestUrl("$baseUrl/movie/sample"))
        assertFalse(CrestHomepage.isHomepageRequestUrl("$baseUrl/movie/sample/"))
        assertFalse(CrestHomepage.isHomepageRequestUrl("$baseUrl/?s=avatar"))
        assertFalse(CrestHomepage.isHomepageRequestUrl("$baseUrl/page/2"))
        assertFalse(CrestHomepage.isHomepageRequestUrl("http://uncutmaza.cc/"))
        assertFalse(CrestHomepage.isHomepageRequestUrl("https://example.com/"))
    }

    @Test
    fun findHomepage_acceptsOnlyRootListing_andIgnoresDetailOrSearchSnapshots() {
        val storage = InMemoryStorage()
        val store = ImportedPagesStore(storage, clock = { 10_000L })

        assertTrue(store.findHomepage() is HomepageSnapshotLookup.Missing)

        val detail = store.save("$baseUrl/movie/sample", detailHtml("Sample Movie 1080p"))
        assertTrue(detail is ImportSaveResult.Success)
        assertTrue(
            "A detail snapshot alone must not satisfy the homepage lookup",
            store.findHomepage() is HomepageSnapshotLookup.Missing
        )

        val search = store.save("$baseUrl/?s=avatar", listingHtml(listOf("/avatar" to "Avatar 720p")))
        assertTrue(search is ImportSaveResult.Success)
        assertTrue(
            "A search snapshot alone must not satisfy the homepage lookup",
            store.findHomepage() is HomepageSnapshotLookup.Missing
        )

        val saved = store.save(
            baseUrl, // no trailing slash: must canonicalize to the same root key
            listingHtml(listOf("/one" to "Home One 1080p", "/two" to "Home Two 720p"))
        )
        assertTrue(saved is ImportSaveResult.Success)
        val homepage = store.findHomepage()
        assertTrue(homepage is HomepageSnapshotLookup.Found)
        homepage as HomepageSnapshotLookup.Found
        assertEquals(rootUrl, homepage.snapshot.url)
        assertEquals(ImportedPageType.LISTING, homepage.snapshot.pageType)
        assertEquals(2, homepage.snapshot.cardCount)

        // Detail pages that also carry related cards stay DETAIL and never become homepage listings.
        val detailWithCards = store.save(
            "$baseUrl/movie/related",
            "<html><head><title>Related Movie</title></head><body>" +
                "<h1 class=\"entry-title\">Related Movie 1080p</h1>" +
                "<a href=\"/other\" data-title=\"Other Movie 720p\"></a>" +
                "</body></html>"
        )
        assertTrue(detailWithCards is ImportSaveResult.Success)
        assertEquals(
            ImportedPageType.DETAIL,
            (detailWithCards as ImportSaveResult.Success).snapshot.pageType
        )
        assertEquals(0, detailWithCards.snapshot.cardCount)

        // A snapshot with a wrong page type occupying the root key is reported as WrongPageType.
        val wrongStorage = InMemoryStorage()
        val detailAtRoot = ImportedPageSnapshot(
            url = rootUrl,
            html = detailHtml("Wrong Type"),
            importedAtMillis = 5_000L,
            pageType = ImportedPageType.DETAIL
        )
        wrongStorage.data[keyFor(rootUrl)] = buildString {
            append("CREST2\n").append(detailAtRoot.url).append('\n')
            append(detailAtRoot.importedAtMillis).append('\n')
            append("DETAIL\n0\n")
            append(Base64.getEncoder().encodeToString("Detail".toByteArray(Charsets.UTF_8))).append('\n')
            append(detailAtRoot.html)
        }
        val wrongStore = ImportedPagesStore(wrongStorage, clock = { 10_000L })
        val lookup = wrongStore.findHomepage()
        assertTrue(lookup is HomepageSnapshotLookup.WrongPageType)
        assertEquals(ImportedPageType.DETAIL, (lookup as HomepageSnapshotLookup.WrongPageType).pageType)
    }

    // ---------- Provider-backed homepage path ----------

    @Test
    fun importedHomepage_withCardsProducesNonEmptyMappedItemsWithoutNetwork() = runBlocking {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50_000L })
        val saved = store.save(
            rootUrl,
            listingHtml(
                listOf(
                    "/movie/one" to "Download Movie One 1080p WEB-DL",
                    "/movie/two" to "Movie Two 720p"
                )
            )
        )
        assertTrue(saved is ImportSaveResult.Success)

        val requested = mutableListOf<String>()
        val source = HtmlCrestDataSource(
            network = CrestNetwork(RecordingTransport(requested) { url ->
                HttpResponseSnapshot(url = url, statusCode = 500, body = "unexpected network call")
            }),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find,
            homepageLookupProvider = store::findHomepage
        )

        val home = source.fetchHomepage(1)
        assertTrue(home is CrestSourceResult.Success)
        val data = (home as CrestSourceResult.Success)
        assertEquals(2, data.data.size)
        assertEquals(listOf("Movie One", "Movie Two"), data.data.map { it.title })
        assertEquals(listOf("$baseUrl/movie/one", "$baseUrl/movie/two"), data.data.map { it.url })
        assertEquals("$baseUrl/thumb.jpg", data.data[0].posterUrl)
        assertEquals(VideoQuality.Q1080, data.data[0].quality)
        assertEquals(VideoQuality.Q720, data.data[1].quality)
        assertTrue("Snapshot homepage must not trigger a live HTTP request", requested.isEmpty())
        assertEquals(AccessStatus.OK_HTML, data.diagnostic.status)
        assertTrue(data.diagnostic.fromSnapshot)
        assertTrue(data.diagnostic.detail.orEmpty().contains("No live HTTP request"))

        // The exact mapping CrestProvider uses to build HomePageResponse items.
        val cards = CrestHomepage.mapHomepageItems(data.data, baseUrl)
        assertEquals(2, cards.size)
        assertEquals("Movie One", cards[0].name)
        assertEquals("$baseUrl/movie/one", cards[0].url)
        assertEquals("$baseUrl/thumb.jpg", cards[0].posterUrl)
        assertEquals(VideoQuality.Q1080, cards[0].quality)
        assertEquals("Movie Two", cards[1].name)
        assertEquals(VideoQuality.Q720, cards[1].quality)
    }

    @Test
    fun missingHomepage_givesExactImportInstructionAndKeepsLiveCloudflareDiagnostic() = runBlocking {
        val requested = mutableListOf<String>()
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 1_000L })
        val source = HtmlCrestDataSource(
            network = CrestNetwork(challengeTransport(requested)),
            baseUrl = baseUrl,
            homepageLookupProvider = store::findHomepage
        )

        val result = source.fetchHomepage(1)
        assertTrue(result is CrestSourceResult.Failure)
        val diagnostic = (result as CrestSourceResult.Failure).diagnostic
        assertEquals(
            "Homepage not imported. Open Website Browser, navigate to https://uncutmaza.cc/, " +
                "wait for the video listing to appear, then select Import Current Page.",
            diagnostic.message
        )
        assertEquals(CrestHomepage.HOMEPAGE_MISSING_MESSAGE, diagnostic.message)
        // Live fallback is still attempted with the root URL, and its Cloudflare 403
        // classification remains visible rather than being reported as a parsing error.
        assertEquals(listOf(rootUrl), requested)
        assertEquals(AccessStatus.CHALLENGE_PAGE, diagnostic.status)
        assertTrue(diagnostic.detail.orEmpty().contains("Cloudflare challenge page detected (HTTP 403)"))
        assertTrue(diagnostic.detail.orEmpty().contains(rootUrl))
        assertTrue(diagnostic.detail.orEmpty().contains("No imported homepage snapshot is stored"))
        assertFalse(diagnostic.fromSnapshot)
    }

    @Test
    fun expiredHomepage_doesNotSilentlyWorkAndDoesNotMakeLiveRequest() = runBlocking {
        var now = 10_000L
        val storage = InMemoryStorage()
        val store = ImportedPagesStore(storage, clock = { now })
        assertTrue(
            store.save(rootUrl, listingHtml(listOf("/home" to "Home Movie 1080p"))) is ImportSaveResult.Success
        )
        now += ImportedPagesStore.EXPIRATION_MILLIS + 1L

        val requested = mutableListOf<String>()
        val source = HtmlCrestDataSource(
            network = CrestNetwork(RecordingTransport(requested) { url ->
                HttpResponseSnapshot(url = url, statusCode = 200, body = listingHtml(listOf("/x" to "X 1080p")))
            }),
            baseUrl = baseUrl,
            homepageLookupProvider = store::findHomepage
        )

        val result = source.fetchHomepage(1)
        assertTrue(result is CrestSourceResult.Failure)
        val diagnostic = (result as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.SNAPSHOT_EXPIRED, diagnostic.status)
        assertTrue(diagnostic.message.contains("expired", ignoreCase = true))
        assertTrue(diagnostic.message.contains(rootUrl))
        assertTrue(diagnostic.message.contains("Import Current Page"))
        assertTrue("Expired homepage must not silently fall back to another snapshot or live HTML", requested.isEmpty())
        assertTrue("Expired snapshot should be removed", storage.data.isEmpty())
        assertTrue(store.findHomepage() is HomepageSnapshotLookup.Missing)
    }

    @Test
    fun detailAndSearchSnapshots_neverReplaceHomepage() = runBlocking {
        // Store contains a detail snapshot and a search snapshot, but no homepage.
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50_000L })
        store.save("$baseUrl/movie/sample", detailHtml("Sample Movie 1080p"))
        store.save("$baseUrl/?s=avatar", listingHtml(listOf("/avatar" to "Avatar 720p")))

        val requested = mutableListOf<String>()
        val source = HtmlCrestDataSource(
            network = CrestNetwork(challengeTransport(requested)),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find,
            homepageLookupProvider = store::findHomepage
        )

        val home = source.fetchHomepage(1)
        assertTrue(home is CrestSourceResult.Failure)
        assertEquals(CrestHomepage.HOMEPAGE_MISSING_MESSAGE, (home as CrestSourceResult.Failure).diagnostic.message)
        assertEquals(listOf(rootUrl), requested)

        // Detail and search snapshot paths still work without network.
        val detail = source.fetchDetail("$baseUrl/movie/sample")
        assertTrue(detail is CrestSourceResult.Success)
        assertEquals("Sample Movie", (detail as CrestSourceResult.Success).data.title)
        val search = source.search("avatar")
        assertTrue(search is CrestSourceResult.Success)
        assertEquals(listOf("Avatar"), (search as CrestSourceResult.Success).data.map { it.title })
        assertEquals("Search snapshot should not add a network request", listOf(rootUrl), requested)

        // A synthetic provider that tries to serve a DETAIL snapshot for the root URL is
        // rejected explicitly, and no live HTTP request is attempted.
        val rejectedRequests = mutableListOf<String>()
        val synthetic = HtmlCrestDataSource(
            network = CrestNetwork(forbiddenNetwork(rejectedRequests)),
            baseUrl = baseUrl,
            importedSnapshotProvider = { url ->
                if (url == rootUrl) {
                    ImportedPageSnapshot(
                        url = rootUrl,
                        html = detailHtml("Not A Homepage"),
                        importedAtMillis = 1L,
                        pageType = ImportedPageType.DETAIL
                    )
                } else {
                    null
                }
            }
        )
        val wrongType = synthetic.fetchHomepage(1)
        assertTrue(wrongType is CrestSourceResult.Failure)
        val wrongDiagnostic = (wrongType as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.PARSING_ERROR, wrongDiagnostic.status)
        assertTrue(wrongDiagnostic.message.contains("Detail page", ignoreCase = true))
        assertTrue(wrongDiagnostic.message.contains("not the homepage listing", ignoreCase = true))
        assertTrue(wrongDiagnostic.message.contains(CrestHomepage.HOMEPAGE_MISSING_MESSAGE))
        assertTrue("Wrong page type must fail before any live request", rejectedRequests.isEmpty())
    }

    // ---------- Parser versus challenge versus mapping diagnostics ----------

    @Test
    fun homepageDiagnostics_distinguishNoCardsParserFailureChallengeAndMappingEmpty() = runBlocking {
        val noCardsRequests = mutableListOf<String>()
        val cardlessHtml =
            "<html><head><title>UncutMaza</title></head><body><p>Some page text but no listing cards.</p></body></html>"
        val importedNoCards = HtmlCrestDataSource(
            network = CrestNetwork(forbiddenNetwork(noCardsRequests)),
            baseUrl = baseUrl,
            importedSnapshotProvider = { url ->
                if (url == rootUrl) {
                    ImportedPageSnapshot(rootUrl, cardlessHtml, 1L, ImportedPageType.LISTING, "UncutMaza", 0)
                } else {
                    null
                }
            }
        ).fetchHomepage(1)
        assertTrue(importedNoCards is CrestSourceResult.Failure)
        val noCardsDiag = (importedNoCards as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.PARSING_ERROR, noCardsDiag.status)
        assertEquals(CrestHomepage.IMPORTED_HOMEPAGE_NO_CARDS_MESSAGE, noCardsDiag.message)
        assertTrue(noCardsDiag.message.contains("imported homepage snapshot", ignoreCase = true))
        assertTrue(noCardsRequests.isEmpty())

        // Skeleton snapshot through a synthetic provider also fails as imported no-cards.
        val skeleton = HtmlCrestDataSource(
            network = CrestNetwork(forbiddenNetwork(mutableListOf())),
            baseUrl = baseUrl,
            importedSnapshotProvider = { url ->
                if (url == rootUrl) ImportedPageSnapshot(rootUrl, emptySkeleton, 1L, null, "", 0) else null
            }
        ).fetchHomepage(1)
        assertTrue(skeleton is CrestSourceResult.Failure)
        assertEquals(AccessStatus.PARSING_ERROR, (skeleton as CrestSourceResult.Failure).diagnostic.status)

        // Live HTML fetched but parser found no cards: distinct parser-failure diagnostic.
        val parserRequests = mutableListOf<String>()
        val parserSource = HtmlCrestDataSource(
            network = CrestNetwork(RecordingTransport(parserRequests) { url ->
                HttpResponseSnapshot(url = url, statusCode = 200, contentType = "text/html", body = cardlessHtml)
            }),
            baseUrl = baseUrl,
            homepageLookupProvider = { HomepageSnapshotLookup.Missing }
        )
        val parserResult = parserSource.fetchHomepage(1)
        assertTrue(parserResult is CrestSourceResult.Failure)
        val parserDiag = (parserResult as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.PARSING_ERROR, parserDiag.status)
        assertEquals(CrestHomepage.PARSER_FAILED_MESSAGE, parserDiag.message)
        assertTrue(parserDiag.message.contains("Parser failed"))
        assertTrue(parserDiag.detail.orEmpty().contains("not a Cloudflare challenge", ignoreCase = true))
        assertTrue(parserDiag.detail.orEmpty().contains(CrestHomepage.HOMEPAGE_MISSING_MESSAGE))

        // Live Cloudflare HTTP 403 remains a challenge, not a parser failure.
        val challengeRequests = mutableListOf<String>()
        val challengeSource = HtmlCrestDataSource(
            network = CrestNetwork(challengeTransport(challengeRequests)),
            baseUrl = baseUrl,
            homepageLookupProvider = { HomepageSnapshotLookup.Missing }
        )
        val challenge = (challengeSource.fetchHomepage(1) as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.CHALLENGE_PAGE, challenge.status)
        assertEquals(CrestHomepage.HOMEPAGE_MISSING_MESSAGE, challenge.message)
        assertTrue(challenge.detail.orEmpty().contains("Cloudflare challenge page detected (HTTP 403)"))

        // All homepage failure messages are distinct from one another.
        assertEquals(
            4,
            setOf(
                CrestHomepage.HOMEPAGE_MISSING_MESSAGE,
                CrestHomepage.IMPORTED_HOMEPAGE_NO_CARDS_MESSAGE,
                CrestHomepage.PARSER_FAILED_MESSAGE,
                CrestHomepage.MAPPING_EMPTY_MESSAGE
            ).size
        )
        assertTrue(CrestHomepage.MAPPING_EMPTY_MESSAGE.contains("no CloudStream items"))
        assertTrue(CrestHomepage.MAPPING_EMPTY_MESSAGE.contains(rootUrl))
    }

    @Test
    fun mappingValidation_filtersInvalidItemsAndMapsParsedCards() {
        val html = listingHtml(
            listOf(
                "/movie/one" to "Download Movie One 1080p",
                rootUrl to "Homepage Link 720p",
                "$baseUrl/?s=avatar" to "Search Link 720p",
                "/movie/two" to "   "
            )
        )
        val parsed = CrestParser.parseListingHtml(html, rootUrl)
        // The parser keeps three cards (blank title dropped); homepage/search links are
        // filtered by homepage mapping so they can never become Latest Videos cards.
        assertEquals(3, parsed.size)
        val cards = CrestHomepage.mapHomepageItems(parsed, baseUrl)
        assertEquals(1, cards.size)
        assertEquals("Movie One", cards[0].name)
        assertEquals("$baseUrl/movie/one", cards[0].url)
        assertEquals(VideoQuality.Q1080, cards[0].quality)

        // Direct mapping guards reject blank titles, non-HTTP URLs, the homepage URL,
        // and search URLs. If everything is invalid the provider treats mapping as empty.
        val invalid = listOf(
            ParsedItem(title = "  ", url = "/movie/blank"),
            ParsedItem(title = "Bad scheme", url = "javascript:alert(1)"),
            ParsedItem(title = "Homepage itself", url = rootUrl),
            ParsedItem(title = "Search page", url = "$baseUrl/?s=avatar"),
            ParsedItem(title = "External", url = "https://example.com/movie/x")
        )
        assertTrue(CrestHomepage.mapHomepageItems(invalid, baseUrl).isEmpty())

        val duplicate = listOf(
            ParsedItem(title = "First", url = "/movie/same"),
            ParsedItem(title = "Second", url = "$baseUrl/movie/same/")
        )
        val deduped = CrestHomepage.mapHomepageItems(duplicate, baseUrl)
        assertEquals(1, deduped.size)
        assertEquals("First", deduped[0].name)
    }

    @Test
    fun existingSearchDetailAndVideoSourcesStillWorkWithHomepageImportPresent() = runBlocking {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 80_000L })
        store.save(rootUrl, listingHtml(listOf("/home" to "Home Movie 1080p")))
        store.save("$baseUrl/?s=avatar", listingHtml(listOf("/avatar" to "Avatar 720p")))
        store.save("$baseUrl/movie/sample", detailHtml("Sample Movie 1080p"))

        val requested = mutableListOf<String>()
        val source = HtmlCrestDataSource(
            network = CrestNetwork(forbiddenNetwork(requested)),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find,
            homepageLookupProvider = store::findHomepage
        )

        val home = source.fetchHomepage(1)
        assertTrue(home is CrestSourceResult.Success)
        assertEquals("Home Movie", (home as CrestSourceResult.Success).data.single().title)

        val search = source.search("avatar")
        assertTrue(search is CrestSourceResult.Success)
        assertEquals("Avatar", (search as CrestSourceResult.Success).data.single().title)

        val detail = source.fetchDetail("$baseUrl/movie/sample")
        assertTrue(detail is CrestSourceResult.Success)
        assertEquals("Sample Movie", (detail as CrestSourceResult.Success).data.title)

        val sources = source.fetchVideoSources("$baseUrl/movie/sample")
        assertTrue(sources is CrestSourceResult.Success)
        assertEquals(1, (sources as CrestSourceResult.Success).data.size)

        assertTrue(requested.isEmpty())
    }

    // ---------- Settings helpers ----------

    @Test
    fun settingsShowsDetailPageWarningOnlyWhenHomepageListingIsMissing() {
        val detailSummary = ImportedPageSummary(
            url = "$baseUrl/movie/sample",
            importedAtMillis = 20_000L,
            pageType = ImportedPageType.DETAIL,
            htmlChars = 1_000,
            title = "Sample Movie",
            cardCount = 0
        )
        val searchSummary = ImportedPageSummary(
            url = "$baseUrl/?s=avatar",
            importedAtMillis = 21_000L,
            pageType = ImportedPageType.SEARCH,
            htmlChars = 1_000,
            title = "Search",
            cardCount = 1
        )
        val homepageSummary = ImportedPageSummary(
            url = rootUrl,
            importedAtMillis = 10_000L,
            pageType = ImportedPageType.LISTING,
            htmlChars = 4_000,
            title = "Home",
            cardCount = 12
        )
        val wrongRootSummary = homepageSummary.copy(
            pageType = ImportedPageType.DETAIL,
            cardCount = 0
        )

        assertEquals(
            "Your last imported page is a video detail page. Crest still needs the homepage listing to populate Latest Videos.",
            CrestSettingsStatus.DETAIL_PAGE_HOMEPAGE_WARNING
        )
        assertEquals(
            "Your last imported page is a video detail page. Crest still needs the homepage listing to populate Latest Videos.",
            CrestSettingsStatus.detailPageHomepageWarning(detailSummary, listOf(detailSummary))
        )
        // Warning remains while only a search snapshot exists alongside the detail import.
        assertEquals(
            CrestSettingsStatus.DETAIL_PAGE_HOMEPAGE_WARNING,
            CrestSettingsStatus.detailPageHomepageWarning(detailSummary, listOf(detailSummary, searchSummary))
        )
        // A valid homepage LISTING snapshot resolves the warning.
        assertNull(
            CrestSettingsStatus.detailPageHomepageWarning(
                detailSummary,
                listOf(detailSummary, homepageSummary)
            )
        )
        // A root snapshot of the wrong type does not count as a homepage listing.
        assertTrue(CrestSettingsStatus.homepageListingAvailable(listOf(homepageSummary)))
        assertFalse(CrestSettingsStatus.homepageListingAvailable(listOf(wrongRootSummary)))
        assertEquals(
            CrestSettingsStatus.DETAIL_PAGE_HOMEPAGE_WARNING,
            CrestSettingsStatus.detailPageHomepageWarning(detailSummary, listOf(detailSummary, wrongRootSummary))
        )
        // Non-detail last imports do not show the detail-page warning.
        assertNull(CrestSettingsStatus.detailPageHomepageWarning(searchSummary, listOf(searchSummary)))
        assertNull(CrestSettingsStatus.detailPageHomepageWarning(homepageSummary, listOf(homepageSummary)))
        assertNull(CrestSettingsStatus.detailPageHomepageWarning(null, emptyList()))
        assertNotNull(CrestSettingsStatus.HOMEPAGE_MISSING_INSTRUCTION)
    }

    @Test
    fun settingsStatusHandlesExpiredSnapshotHonestly() {
        val badge = CrestSettingsStatus.htmlSourceBadge(AccessStatus.SNAPSHOT_EXPIRED)
        assertEquals("Snapshot expired", badge.label)
        assertEquals(CrestBadgeTone.WARNING, badge.tone)
        assertTrue(
            CrestSettingsStatus.htmlSourceSummary(AccessStatus.SNAPSHOT_EXPIRED)
                .contains("expired", ignoreCase = true)
        )
        val overview = CrestSettingsStatus.overview(
            credentials = AuthorizedCredentials(),
            lastStatus = AccessStatus.SNAPSHOT_EXPIRED,
            lastStatusText = "The imported homepage snapshot expired. Open Website Browser...",
            snapshotCount = 0
        )
        assertEquals("Snapshot expired", overview.htmlSource.label)
        assertEquals(CrestBadgeTone.WARNING, overview.htmlSource.tone)
        assertNull(overview.challengeMessage)
        assertNotNull(overview.recentError)
        assertTrue(overview.recentError!!.contains("expired", ignoreCase = true))
    }
}
