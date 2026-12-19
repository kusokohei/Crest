package com.crest

import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class CrestImportV42Test {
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

    private fun listingHtml(
        cards: List<Pair<String, String>>,
        title: String = "UncutMaza Listing"
    ): String {
        val body = cards.joinToString("\n") { (href, cardTitle) ->
            """
              <a href="$href" data-title="$cardTitle">
                <img class="video-main-thumb" src="data:image/svg+xml;base64,PHN2Zz4=" data-lazy-src="/thumb.jpg">
                <span class="hd-video">HD</span>
              </a>
            """.trimIndent()
        }
        return "<html><head><title>$title</title></head><body><main>$body</main></body></html>"
    }

    private fun detailHtml(title: String, documentTitle: String = "Detail - UncutMaza"): String = """
        <html>
          <head>
            <title>$documentTitle</title>
            <meta property="og:image" content="/poster.jpg">
            <meta name="description" content="Detail description.">
          </head>
          <body>
            <h1 class="entry-title">$title</h1>
            <video class="js-fluid-player">
              <source src="https://cdn.example.com/movie-1080p.mp4" type="video/mp4" label="1080p">
              <track kind="subtitles" src="/subs/en.vtt" srclang="en" label="English">
            </video>
          </body>
        </html>
    """.trimIndent()

    private fun probe(
        url: String = rootUrl,
        title: String = "UncutMaza",
        readyState: String = "complete",
        html: String,
        bodyTextLength: Int = 120,
        cardCount: Int = 0,
        hasDetailTitle: Boolean = false,
        videoCount: Int = 0,
        bodyTextSample: String = "Latest videos"
    ) = WebViewPageProbe(
        url = url,
        title = title,
        readyState = readyState,
        html = html,
        bodyTextLength = bodyTextLength,
        cardCount = cardCount,
        hasDetailTitle = hasDetailTitle,
        videoCount = videoCount,
        bodyTextSample = bodyTextSample
    )

    private fun failingTransport(requested: MutableList<String>? = null): CrestHttpTransport {
        return object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                requested?.add(url)
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 403,
                    contentType = "text/html",
                    body = "<html><body>blocked</body></html>",
                    headers = mapOf("CF-Mitigated" to "challenge")
                )
            }
        }
    }

    // ---------- 39-character empty document rejection ----------

    @Test
    fun save_rejects39CharacterEmptyDocumentSkeleton() {
        assertEquals(
            "The reported empty homepage document must be exactly 39 characters",
            39,
            emptySkeleton.length
        )
        assertTrue(ImportedPagesStore.isEmptyDocumentSkeleton(emptySkeleton))

        val storage = InMemoryStorage()
        val store = ImportedPagesStore(storage, clock = { 1_234L })
        val result = store.save(rootUrl, emptySkeleton)

        assertTrue(result is ImportSaveResult.Rejected)
        val message = (result as ImportSaveResult.Rejected).message
        assertTrue(message.contains("empty HTML document", ignoreCase = true))
        assertTrue(storage.data.isEmpty())
        assertNull(store.find(rootUrl))
        assertNull(store.find(baseUrl))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun save_rejectsDocumentWithOnlyEmptyBody() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 1L })
        val result = store.save(rootUrl, "<html><head><title>UncutMaza</title></head><body>   \n </body></html>")
        assertTrue(result is ImportSaveResult.Rejected)
        assertTrue((result as ImportSaveResult.Rejected).message.contains("empty HTML document", ignoreCase = true))
        assertTrue(store.list().isEmpty())
    }

    // ---------- JavaScript callback decoding ----------

    @Test
    fun javascriptCallback_decodesStructuredProbeExactlyOnce() {
        val mapper = ObjectMapper()
        val html = listingHtml(listOf("/video-one" to "Download Video One 1080p"), "UncutMaza Home")
        val raw = mapper.writeValueAsString(
            mapOf(
                "url" to rootUrl,
                "title" to "UncutMaza Home",
                "readyState" to "complete",
                "html" to html,
                "bodyTextLength" to 250,
                "cardCount" to 1,
                "hasDetailTitle" to false,
                "videoCount" to 0,
                "bodyTextSample" to "Latest videos"
            )
        )

        val probe = CrestJavascriptResult.decodeProbe(raw)
        assertNotNull(probe)
        probe!!
        assertEquals(rootUrl, probe.url)
        assertEquals("UncutMaza Home", probe.title)
        assertEquals("complete", probe.readyState)
        assertEquals(html, probe.html)
        assertEquals(250, probe.bodyTextLength)
        assertEquals(1, probe.cardCount)
        assertFalse(probe.hasDetailTitle)
        assertEquals(0, probe.videoCount)
        assertEquals("Latest videos", probe.bodyTextSample)
        // The HTML is actual markup, never a JSON-encoded string literal.
        assertTrue(probe.html.startsWith("<html>"))
        assertFalse(probe.html.startsWith("\""))
        assertTrue(CrestImportReadiness.isReadyForImport(probe))
        assertEquals(CrestImportReadiness.Readiness.READY, CrestImportReadiness.check(probe))

        // A JSON-encoded JSON payload must not be decoded a second time.
        val doubleEncoded = mapper.writeValueAsString(raw)
        assertNull(CrestJavascriptResult.decodeProbe(doubleEncoded))
        // A bare JSON string (legacy callback shape or encoded HTML) is not a probe.
        assertNull(CrestJavascriptResult.decodeProbe(mapper.writeValueAsString(html)))
        // The html field must be a JSON string, not an object or array.
        assertNull(
            CrestJavascriptResult.decodeProbe(
                mapper.writeValueAsString(
                    mapOf("url" to rootUrl, "readyState" to "complete", "html" to mapOf("nested" to true))
                )
            )
        )
        assertNull(CrestJavascriptResult.decodeProbe("null"))
        assertNull(CrestJavascriptResult.decodeProbe(""))
        assertNull(CrestJavascriptResult.decodeProbe("not json"))

        // Legacy string decoding still works for plain string callback values.
        assertEquals(html, CrestJavascriptResult.decodeString(mapper.writeValueAsString(html)))
    }

    // ---------- Readiness / loading states ----------

    @Test
    fun readiness_requiresCompleteStateRenderedContentAndAllowedOrigin() {
        val html = listingHtml(listOf("/card" to "Card One"), "Home")
        val ready = probe(url = rootUrl, html = html, cardCount = 1)
        assertTrue(CrestImportReadiness.isReadyForImport(ready))
        assertEquals(CrestImportReadiness.Readiness.READY, CrestImportReadiness.check(ready))

        // Still loading: wait even if stale card counts are present.
        val loading = ready.copy(readyState = "loading")
        assertFalse(CrestImportReadiness.isReadyForImport(loading))
        assertEquals(CrestImportReadiness.Readiness.WAIT, CrestImportReadiness.check(loading))
        assertEquals(
            CrestImportReadiness.Readiness.WAIT,
            CrestImportReadiness.check(ready.copy(readyState = "interactive"))
        )

        // about:blank / non-UncutMaza URLs are never accepted.
        val aboutBlank = probe(
            url = "about:blank",
            html = emptySkeleton,
            bodyTextLength = 0,
            bodyTextSample = ""
        )
        assertFalse(CrestImportReadiness.isReadyForImport(aboutBlank))
        assertEquals(CrestImportReadiness.Readiness.INVALID_URL, CrestImportReadiness.check(aboutBlank))
        assertFalse(CrestImportReadiness.shouldAttemptSaveAfterTimeout(aboutBlank))

        val otherOrigin = probe(url = "https://example.com/", html = html, cardCount = 1)
        assertFalse(CrestImportReadiness.isReadyForImport(otherOrigin))
        assertEquals(CrestImportReadiness.Readiness.INVALID_URL, CrestImportReadiness.check(otherOrigin))

        // Initial empty document skeleton: keep waiting, then show the rendering message.
        val skeletonProbe = probe(
            url = rootUrl,
            html = emptySkeleton,
            bodyTextLength = 0,
            bodyTextSample = ""
        )
        assertFalse(CrestImportReadiness.isReadyForImport(skeletonProbe))
        assertEquals(CrestImportReadiness.Readiness.WAIT, CrestImportReadiness.check(skeletonProbe))
        assertFalse(CrestImportReadiness.shouldAttemptSaveAfterTimeout(skeletonProbe))

        assertFalse(CrestImportReadiness.isReadyForImport(null))
        assertEquals(CrestImportReadiness.Readiness.WAIT, CrestImportReadiness.check(null))
        assertFalse(CrestImportReadiness.shouldAttemptSaveAfterTimeout(null))

        val detail = probe(
            url = "$baseUrl/movie/x",
            html = detailHtml("Movie"),
            bodyTextLength = 80,
            hasDetailTitle = true,
            videoCount = 1,
            bodyTextSample = "Movie"
        )
        assertTrue(CrestImportReadiness.isReadyForImport(detail))
        assertEquals(CrestImportReadiness.Readiness.READY, CrestImportReadiness.check(detail))

        val noResultsHtml =
            "<html><body><p>Sorry, but nothing matched your search terms.</p></body></html>"
        val noResults = probe(
            url = "$baseUrl/?s=zzz",
            html = noResultsHtml,
            bodyTextLength = 48,
            bodyTextSample = "Sorry, but nothing matched your search terms."
        )
        assertTrue(CrestImportReadiness.isReadyForImport(noResults))
        assertEquals(CrestImportReadiness.Readiness.READY, CrestImportReadiness.check(noResults))

        // A complete page with text but no supported markers is handed to the store
        // at timeout so the rejection message can explain what is missing.
        val unsupported = probe(
            url = "$baseUrl/about",
            html = "<html><body><h1>About Us</h1><p>Some generic page text.</p></body></html>",
            bodyTextLength = 40,
            bodyTextSample = "About Us Some generic page text."
        )
        assertFalse(CrestImportReadiness.isReadyForImport(unsupported))
        assertTrue(CrestImportReadiness.shouldAttemptSaveAfterTimeout(unsupported))

        assertEquals(8000L, CrestImportReadiness.MAX_RENDER_WAIT_MS)
        assertEquals(400L, CrestImportReadiness.POLL_INTERVAL_MS)
        assertEquals(
            "The page has not finished rendering. Wait for the website to load, then try importing again.",
            CrestImportReadiness.RENDERING_MESSAGE
        )
        assertTrue(CrestImportReadiness.PROBE_SCRIPT.contains("readyState"))
        assertTrue(CrestImportReadiness.PROBE_SCRIPT.contains("outerHTML"))
        assertTrue(CrestImportReadiness.PROBE_SCRIPT.contains("a[data-title]"))
        assertTrue(CrestImportReadiness.PROBE_SCRIPT.contains("h1.entry-title"))
        assertFalse(CrestImportReadiness.PROBE_SCRIPT.contains("cookie", ignoreCase = true))
    }

    // ---------- Import validation ----------

    @Test
    fun save_rejectsIncompleteHtmlAndUnsupportedPagesWithUnderstandableErrors() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 1_000L })

        fun assertRejected(url: String, html: String, expectedFragment: String) {
            val result = store.save(url, html)
            assertTrue("Expected rejection for $url", result is ImportSaveResult.Rejected)
            val message = (result as ImportSaveResult.Rejected).message
            assertTrue(
                "Expected message containing '$expectedFragment' but was: $message",
                message.contains(expectedFragment, ignoreCase = true)
            )
            assertTrue(store.list().isEmpty())
        }

        assertRejected(rootUrl, "not an HTML document at all", "complete HTML document")
        assertRejected(rootUrl, emptySkeleton, "empty HTML document")
        assertRejected(
            rootUrl,
            "<html><body>plain text only, no document structure</body></html>",
            "no video listing cards"
        )
        assertRejected(
            rootUrl,
            "<html><body><h1>About</h1><p>Some words.</p></body></html>",
            "h1.entry-title"
        )
        assertRejected(
            rootUrl,
            "<html><body><a href=\"javascript:void(0)\" data-title=\"Broken Card\"></a></body></html>",
            "none could be parsed"
        )
        assertNull(store.find(rootUrl))
    }

    // ---------- Root normalization and homepage snapshot matching ----------

    @Test
    fun rootUrlNormalizationAndHomepageSnapshotMatching() = runBlocking {
        assertEquals(rootUrl, ImportedPagesStore.canonicalize("https://uncutmaza.cc"))
        assertEquals(rootUrl, ImportedPagesStore.canonicalize("https://uncutmaza.cc/"))
        assertEquals(rootUrl, ImportedPagesStore.canonicalize("HTTPS://UNCUTMAZA.CC:443"))
        assertEquals(rootUrl, ImportedPagesStore.canonicalize("https://www.uncutmaza.cc/"))
        assertEquals(rootUrl, ImportedPagesStore.canonicalize("https://uncutmaza.cc/#top"))
        assertNull(ImportedPagesStore.canonicalize("http://uncutmaza.cc/"))
        assertNull(ImportedPagesStore.canonicalize("https://other.example/"))

        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50_000L })
        val saved = store.save(
            "https://uncutmaza.cc",
            listingHtml(
                listOf("/video-one" to "Download Video One 1080p", "/video-two" to "Video Two 720p"),
                "UncutMaza"
            )
        )
        assertTrue(saved is ImportSaveResult.Success)
        val snapshot = (saved as ImportSaveResult.Success).snapshot
        assertEquals(rootUrl, snapshot.url)
        assertEquals(ImportedPageType.LISTING, snapshot.pageType)
        assertEquals(2, snapshot.cardCount)
        assertEquals("UncutMaza", snapshot.title)
        assertTrue(snapshot.html.length > emptySkeleton.length)

        // Both confirmed root forms resolve to the same stored snapshot.
        assertNotNull(store.find("https://uncutmaza.cc"))
        assertNotNull(store.find("https://uncutmaza.cc/"))
        assertNotNull(store.find("https://www.uncutmaza.cc/"))
        assertEquals(snapshot.html, store.find(baseUrl)?.html)

        // Url without query does not match unrelated paths or search pages.
        assertNull(store.find("$baseUrl/?s=avatar"))
        assertNull(store.find("$baseUrl/page/2"))

        val requestedUrls = mutableListOf<String>()
        val source = HtmlCrestDataSource(
            network = CrestNetwork(failingTransport(requestedUrls)),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find
        )
        val home = source.fetchHomepage(1)
        assertTrue(home is CrestSourceResult.Success)
        val data = (home as CrestSourceResult.Success).data
        assertEquals(listOf("Video One", "Video Two"), data.map { it.title })
        assertEquals(listOf("$baseUrl/video-one", "$baseUrl/video-two"), data.map { it.url })
        assertEquals(VideoQuality.Q1080, data[0].quality)
        assertEquals(VideoQuality.Q720, data[1].quality)
        assertTrue("Matching homepage snapshot must not make a network request", requestedUrls.isEmpty())
        assertTrue(home.diagnostic.detail.orEmpty().contains("No live HTTP request"))
    }

    @Test
    fun listingImport_detectsCardsNormalizesTitlesPostersAndDeduplicates() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 9_000L })
        val html = listingHtml(
            listOf(
                "/movie/one" to "Download Movie One 1080p WEB-DL",
                "/movie/one" to "Duplicate Link Should Be Ignored 720p",
                "/movie/two" to "Movie Two 720p"
            ),
            "UncutMaza — Home"
        )
        val result = store.save(rootUrl, html)
        assertTrue(result is ImportSaveResult.Success)
        val snapshot = (result as ImportSaveResult.Success).snapshot

        assertEquals(ImportedPageType.LISTING, snapshot.pageType)
        assertEquals(2, snapshot.cardCount)
        assertEquals("UncutMaza — Home", snapshot.title)
        assertEquals(9_000L, snapshot.importedAtMillis)

        val items = CrestParser.parseListingHtml(snapshot.html, snapshot.url)
        assertEquals(2, items.size)
        assertEquals("Movie One", items[0].title)
        assertEquals(VideoQuality.Q1080, items[0].quality)
        assertEquals("$baseUrl/thumb.jpg", items[0].posterUrl)
        assertEquals("Movie Two", items[1].title)
        assertEquals(VideoQuality.Q720, items[1].quality)

        val summary = store.lastImported()
        assertNotNull(summary)
        assertEquals(rootUrl, summary?.url)
        assertEquals("UncutMaza — Home", summary?.title)
        assertEquals(2, summary?.cardCount)
        assertEquals(ImportedPageType.LISTING, summary?.pageType)
    }

    // ---------- Search matching ----------

    @Test
    fun searchImport_matchesGeneratedUrlExactlyAndRejectsQueryMismatches() = runBlocking {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 5_000L })
        val saved = store.save(
            "https://uncutmaza.cc/?s=avatar",
            listingHtml(listOf("/avatar-1" to "Avatar 1080p"), "Search Results for avatar")
        )
        assertTrue(saved is ImportSaveResult.Success)
        val snapshot = (saved as ImportSaveResult.Success).snapshot
        assertEquals("$baseUrl/?s=avatar", snapshot.url)
        assertEquals(ImportedPageType.SEARCH, snapshot.pageType)
        assertEquals(1, snapshot.cardCount)
        assertEquals(snapshot.url, CrestParser.buildSearchUrl("avatar", baseUrl))
        assertEquals("$baseUrl/?s=avatar", CrestParser.buildSearchUrl("avatar", baseUrl))

        assertNotNull(store.find("$baseUrl/?s=avatar"))
        assertNotNull(store.find("https://uncutmaza.cc?s=avatar"))
        assertNull(store.find("$baseUrl/?s=avatars"))
        assertNull(store.find("$baseUrl/?s=other"))
        assertNull(store.find("$baseUrl/?s=avatar&paged=2"))
        assertNull(store.find(rootUrl))

        val requested = mutableListOf<String>()
        val source = HtmlCrestDataSource(
            network = CrestNetwork(failingTransport(requested)),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find
        )

        val match = source.search("avatar")
        assertTrue(match is CrestSourceResult.Success)
        assertEquals(listOf("Avatar"), (match as CrestSourceResult.Success).data.map { it.title })
        assertTrue(requested.isEmpty())

        val mismatch = source.search("other")
        assertTrue(mismatch is CrestSourceResult.Failure)
        val mismatchDiagnostic = (mismatch as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.CHALLENGE_PAGE, mismatchDiagnostic.status)
        assertTrue(mismatchDiagnostic.detail.orEmpty().contains("No imported page snapshot matches"))
        assertTrue(mismatchDiagnostic.detail.orEmpty().contains("$baseUrl/?s=other"))
        assertEquals(listOf("$baseUrl/?s=other"), requested)

        // Query encoding preserved: "hello world" -> "?s=hello+world".
        val encoded = store.save(
            "$baseUrl/?s=hello+world",
            listingHtml(listOf("/hw" to "Hello World 720p"), "Search")
        )
        assertTrue(encoded is ImportSaveResult.Success)
        assertEquals("$baseUrl/?s=hello+world", (encoded as ImportSaveResult.Success).snapshot.url)
        assertEquals("$baseUrl/?s=hello+world", CrestParser.buildSearchUrl("hello world", baseUrl))
        val encodedMatch = source.search("hello world")
        assertTrue(encodedMatch is CrestSourceResult.Success)
        assertEquals("Hello World", (encodedMatch as CrestSourceResult.Success).data.first().title)
        assertEquals(1, requested.size)

        val differentEncoding = source.search("hello  world")
        assertTrue(differentEncoding is CrestSourceResult.Failure)
        assertEquals(2, requested.size)
    }

    // ---------- Detail classification ----------

    @Test
    fun detailImport_classifiedByEntryTitleAndParsedWithoutNetwork() = runBlocking {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 77_000L })
        val detailUrl = "$baseUrl/movie/sample"
        val saved = store.save(detailUrl, detailHtml("Download Sample Movie 1080p"))
        assertTrue(saved is ImportSaveResult.Success)
        val snapshot = (saved as ImportSaveResult.Success).snapshot

        assertEquals(detailUrl, snapshot.url)
        assertEquals(ImportedPageType.DETAIL, snapshot.pageType)
        assertEquals("Detail - UncutMaza", snapshot.title)
        assertEquals(0, snapshot.cardCount)

        val detail = CrestParser.parseDetailHtml(snapshot.html, snapshot.url)
        assertNotNull(detail)
        assertEquals("Sample Movie", detail?.title)
        assertEquals("$baseUrl/poster.jpg", detail?.posterUrl)
        assertEquals("Detail description.", detail?.plot)
        assertEquals(detailUrl, detail?.sources?.firstOrNull()?.referer)

        val requested = mutableListOf<String>()
        val source = HtmlCrestDataSource(
            network = CrestNetwork(failingTransport(requested)),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find
        )
        val loaded = source.fetchDetail(detailUrl)
        assertTrue(loaded is CrestSourceResult.Success)
        assertEquals("Sample Movie", (loaded as CrestSourceResult.Success).data.title)
        assertTrue(requested.isEmpty())
    }

    // ---------- No-results search ----------

    @Test
    fun noResultsSearch_isRecognizedAndRejectedWithClearMessage() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 5L })
        val noResultsHtml = """
            <html>
              <head><title>Search - UncutMaza</title></head>
              <body>
                <main>
                  <h1 class="page-title">Search Results</h1>
                  <p>Sorry, but nothing matched your search terms. Please try again with some different keywords.</p>
                </main>
              </body>
            </html>
        """.trimIndent()

        val noResults = store.save("$baseUrl/?s=zzzznothing", noResultsHtml)
        assertTrue(noResults is ImportSaveResult.Rejected)
        assertTrue((noResults as ImportSaveResult.Rejected).message.contains("no results", ignoreCase = true))
        assertNull(store.find("$baseUrl/?s=zzzznothing"))
        assertTrue(store.list().isEmpty())

        val noCardsNoMessage =
            "<html><head><title>Search</title></head><body><p>Generic search page with no cards or message markers.</p></body></html>"
        val generic = store.save("$baseUrl/?s=abc", noCardsNoMessage)
        assertTrue(generic is ImportSaveResult.Rejected)
        assertTrue(
            (generic as ImportSaveResult.Rejected).message
                .contains("did not contain any video listing cards", ignoreCase = true)
        )

        assertTrue(ImportedPagesStore.looksLikeNoResultsText("No results found"))
        assertTrue(ImportedPagesStore.looksLikeNoResultsText("Sorry, but nothing matched your search terms."))
        assertFalse(ImportedPagesStore.looksLikeNoResultsText("Avatar 2 results are listed below"))
        assertFalse(ImportedPagesStore.looksLikeNoResultsText("   "))
    }

    // ---------- Homepage integration / no successful empty response ----------

    @Test
    fun invalidSnapshots_neverProduceSuccessfulEmptyHomepage() = runBlocking {
        // 1) Store refuses the skeleton, so there is no snapshot to serve.
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50L })
        val rejected = store.save(rootUrl, emptySkeleton)
        assertTrue(rejected is ImportSaveResult.Rejected)
        assertNull(store.find(rootUrl))

        // 2) Defense in depth: a synthetic provider still returning an empty skeleton
        // snapshot must yield a failure diagnostic, never Success(emptyList()).
        val skeletonProvider: (String) -> ImportedPageSnapshot? = { url ->
            if (url == rootUrl) {
                ImportedPageSnapshot(rootUrl, emptySkeleton, 1L, null, "", 0)
            } else {
                null
            }
        }
        val sourceWithSkeleton = HtmlCrestDataSource(
            network = CrestNetwork(failingTransport()),
            baseUrl = baseUrl,
            importedSnapshotProvider = skeletonProvider
        )
        val skeletonHome = sourceWithSkeleton.fetchHomepage(1)
        assertTrue(skeletonHome is CrestSourceResult.Failure)
        val skeletonDiag = (skeletonHome as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.PARSING_ERROR, skeletonDiag.status)
        assertTrue(skeletonDiag.message.contains("no video listing cards", ignoreCase = true))

        // 3) A complete but card-less page snapshot (synthetic) also fails.
        val cardlessHtml = "<html><head><title>UncutMaza</title></head><body><p>Some page text but no listing cards.</p></body></html>"
        val cardlessProvider: (String) -> ImportedPageSnapshot? = { url ->
            if (url == rootUrl) {
                ImportedPageSnapshot(rootUrl, cardlessHtml, 1L, ImportedPageType.LISTING, "UncutMaza", 0)
            } else {
                null
            }
        }
        val cardlessHome = HtmlCrestDataSource(
            network = CrestNetwork(failingTransport()),
            baseUrl = baseUrl,
            importedSnapshotProvider = cardlessProvider
        ).fetchHomepage(1)
        assertTrue(cardlessHome is CrestSourceResult.Failure)
        assertEquals(
            AccessStatus.PARSING_ERROR,
            (cardlessHome as CrestSourceResult.Failure).diagnostic.status
        )

        // 4) A valid synthetic snapshot still produces parsed homepage videos.
        val validHtml = listingHtml(listOf("/a" to "Alpha 1080p", "/b" to "Beta 720p"), "Home")
        val validProvider: (String) -> ImportedPageSnapshot? = { url ->
            if (url == rootUrl) {
                ImportedPageSnapshot(rootUrl, validHtml, 1L, ImportedPageType.LISTING, "Home", 2)
            } else {
                null
            }
        }
        val validHome = HtmlCrestDataSource(
            network = CrestNetwork(failingTransport()),
            baseUrl = baseUrl,
            importedSnapshotProvider = validProvider
        ).fetchHomepage(1)
        assertTrue(validHome is CrestSourceResult.Success)
        val items = (validHome as CrestSourceResult.Success).data
        assertEquals(listOf("Alpha", "Beta"), items.map { it.title })
    }

    @Test
    fun legacyStoredEmptySkeletonSnapshotIsDiscardedOnLookup() {
        val storage = InMemoryStorage()
        val canonical = rootUrl
        val key = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        // Legacy v4.1 format: url\ntimestamp\npageType\nhtml (unidentified page type).
        storage.data[key] = "$canonical\n1000\n\n$emptySkeleton"

        val store = ImportedPagesStore(storage, clock = { 2_000L })
        assertNull(store.find(canonical))
        assertTrue("Invalid legacy snapshot should be deleted from storage", storage.data.isEmpty())
        assertTrue(store.list().isEmpty())
    }
}
