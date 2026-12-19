package com.crest

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrestImportedPagesTest {
    private val baseUrl = "https://uncutmaza.cc"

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

    private fun listingHtml(title: String, href: String): String = """
        <html><head><title>UncutMaza</title></head><body>
          <a href="$href" data-title="$title">
            <img class="video-main-thumb" src="data:image/svg+xml,x" data-lazy-src="/thumb.jpg">
            <span class="hd-video">HD</span>
          </a>
        </body></html>
    """.trimIndent()

    private fun detailHtml(title: String): String = """
        <html>
          <head>
            <meta property="og:image" content="/poster.jpg">
            <meta name="description" content="Detail description.">
            <script src="https://uncutmaza.cc/cdn-cgi/challenge-platform/scripts/jsd/main.js"></script>
          </head>
          <body>
            <h1 class="entry-title">$title</h1>
            <video class="js-fluid-player">
              <source src="https://cdn.example.com/movie-1080p.mp4" type="video/mp4" label="1080p">
              <track kind="subtitles" src="/subs/en.vtt" srclang="en" label="English">
            </video>
            <iframe src="https://embed.example.com/player/1"></iframe>
          </body>
        </html>
    """.trimIndent()

    // ---------- URL validation / canonicalization ----------

    @Test
    fun canonicalize_acceptsOnlyUncutMazaHttpsAndNormalizesForm() {
        assertEquals("https://uncutmaza.cc/", ImportedPagesStore.canonicalize("https://uncutmaza.cc"))
        assertEquals("https://uncutmaza.cc/", ImportedPagesStore.canonicalize("https://uncutmaza.cc/"))
        assertEquals("https://uncutmaza.cc/", ImportedPagesStore.canonicalize("HTTPS://UncutMaza.CC:443/#top"))
        assertEquals("https://uncutmaza.cc/", ImportedPagesStore.canonicalize("https://www.uncutmaza.cc/"))
        assertEquals(
            "https://uncutmaza.cc/movie/sample",
            ImportedPagesStore.canonicalize("https://uncutmaza.cc/movie/sample/")
        )
        assertEquals(
            "https://uncutmaza.cc/?s=avatar",
            ImportedPagesStore.canonicalize("https://uncutmaza.cc/?s=avatar")
        )
        assertEquals(
            "https://uncutmaza.cc/movie/sample",
            ImportedPagesStore.canonicalize("https://uncutmaza.cc/movie/sample#player")
        )

        val rejected = listOf(
            null,
            "",
            "   ",
            "http://uncutmaza.cc/",
            "http://www.uncutmaza.cc/",
            "https://uncutmaza.cc.evil.example/",
            "https://eviluncutmaza.cc/",
            "https://sub.uncutmaza.cc/",
            "https://example.com/",
            "https://uncutmaza.cc:8443/",
            "https://user:pass@uncutmaza.cc/",
            "javascript:alert(1)",
            "data:text/html,<html></html>",
            "file:///etc/passwd",
            "about:blank",
            "blob:https://uncutmaza.cc/123",
            "intent://uncutmaza.cc/#Intent;end",
            "https://uncutmaza.cc/movie/with space",
            "https://uncutmaza.cc/movie/\u0000bad"
        )
        for (url in rejected) {
            assertNull("Expected rejection for: $url", ImportedPagesStore.canonicalize(url))
        }
    }

    @Test
    fun decodeJavascriptString_handlesValidNullAndErrorOutput() {
        assertEquals("<html><body>Hi</body></html>", CrestJavascriptResult.decodeString("\"<html><body>Hi</body></html>\""))
        assertEquals(
            "<html>\n<body class=\"x\">Caf\u00e9 &amp; \"quoted\"</body>\n</html>",
            CrestJavascriptResult.decodeString("\"<html>\\n<body class=\\\"x\\\">Caf\\u00e9 &amp; \\\"quoted\\\"</body>\\n</html>\"")
        )
        assertNull(CrestJavascriptResult.decodeString(null))
        assertNull(CrestJavascriptResult.decodeString(""))
        assertNull(CrestJavascriptResult.decodeString("null"))
        assertNull(CrestJavascriptResult.decodeString("123"))
        assertNull(CrestJavascriptResult.decodeString("{\"error\":\"boom\"}"))
        assertNull(CrestJavascriptResult.decodeString("\"unterminated"))
    }

    // ---------- Import validation ----------

    @Test
    fun save_rejectsInvalidOriginEmptyAndUnfinishedChallengeHtml() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 1_000L })
        val html = listingHtml("Sample Video", "/sample")

        val badOrigin = store.save("https://example.com/", html)
        assertTrue(badOrigin is ImportSaveResult.Rejected)
        assertTrue(store.list().isEmpty())

        val httpOrigin = store.save("http://uncutmaza.cc/", html)
        assertTrue(httpOrigin is ImportSaveResult.Rejected)

        val unsafeScheme = store.save("javascript:alert(1)", html)
        assertTrue(unsafeScheme is ImportSaveResult.Rejected)

        for (empty in listOf(null, "", "    \n\t ")) {
            val result = store.save("$baseUrl/", empty)
            assertTrue(result is ImportSaveResult.Rejected)
            assertTrue((result as ImportSaveResult.Rejected).message.contains("empty", ignoreCase = true))
        }

        val notHtml = store.save("$baseUrl/", "just some text, not a document")
        assertTrue(notHtml is ImportSaveResult.Rejected)

        val challenge = store.save(
            "$baseUrl/",
            "<html><head><title>Just a moment...</title></head><body>__cf_chl_opt</body></html>"
        )
        assertTrue(challenge is ImportSaveResult.Rejected)
        assertTrue(challenge is ImportSaveResult.Rejected &&
            challenge.message.contains("Cloudflare", ignoreCase = true))

        assertTrue(store.list().isEmpty())
    }

    // ---------- Page types and parser reuse ----------

    @Test
    fun save_importsListingSearchAndDetailPagesWithDetectedType() {
        val storage = InMemoryStorage()
        val store = ImportedPagesStore(storage, clock = { 10_000L })

        val listing = store.save("$baseUrl/", listingHtml("Download Sample Movie 1080p", "/sample-movie"))
        assertTrue(listing is ImportSaveResult.Success)
        val listingSnapshot = (listing as ImportSaveResult.Success).snapshot
        assertEquals(ImportedPageType.LISTING, listingSnapshot.pageType)
        assertEquals("$baseUrl/", listingSnapshot.url)
        assertEquals(10_000L, listingSnapshot.importedAtMillis)
        assertEquals(listingSnapshot.html, store.find("$baseUrl")?.html)

        val listingItems = CrestParser.parseListingHtml(listingSnapshot.html, listingSnapshot.url)
        assertEquals(1, listingItems.size)
        assertEquals("Sample Movie", listingItems[0].title)
        assertEquals("$baseUrl/sample-movie", listingItems[0].url)
        assertEquals("$baseUrl/thumb.jpg", listingItems[0].posterUrl)
        assertEquals(VideoQuality.Q1080, listingItems[0].quality)

        val searchHtml = listingHtml("Search Result One 720p", "/search-result-one")
        val search = store.save("$baseUrl/?s=avatar", searchHtml)
        assertTrue(search is ImportSaveResult.Success)
        val searchSnapshot = (search as ImportSaveResult.Success).snapshot
        assertEquals(ImportedPageType.SEARCH, searchSnapshot.pageType)
        val searchItems = CrestParser.parseListingHtml(searchSnapshot.html, searchSnapshot.url)
        assertEquals(1, searchItems.size)
        assertEquals("$baseUrl/search-result-one", searchItems[0].url)

        val detailUrl = "$baseUrl/movie/sample"
        val detail = store.save(detailUrl, detailHtml("Download Sample Movie 1080p"))
        assertTrue(detail is ImportSaveResult.Success)
        val detailSnapshot = (detail as ImportSaveResult.Success).snapshot
        assertEquals(ImportedPageType.DETAIL, detailSnapshot.pageType)

        val parsed = CrestParser.parseDetailHtml(detailSnapshot.html, detailSnapshot.url)
        assertNotNull(parsed)
        assertEquals("Sample Movie", parsed?.title)
        assertEquals("$baseUrl/poster.jpg", parsed?.posterUrl)
        assertEquals("Detail description.", parsed?.plot)
        assertEquals(2, parsed?.sources?.size)

        val direct = parsed?.sources?.firstOrNull { it.kind == VideoSourceKind.DIRECT_VIDEO }
        assertNotNull(direct)
        assertEquals("https://cdn.example.com/movie-1080p.mp4", direct?.url)
        assertEquals(VideoQuality.Q1080, direct?.quality)
        assertEquals(detailUrl, direct?.referer)
        assertEquals(1, direct?.subtitles?.size)
        assertEquals("$baseUrl/subs/en.vtt", direct?.subtitles?.first()?.url)
        assertEquals("en", direct?.subtitles?.first()?.lang)
        assertTrue(direct?.headers?.isEmpty() == true)

        val embed = parsed?.sources?.firstOrNull { it.kind == VideoSourceKind.IFRAME_EMBED }
        assertEquals("https://embed.example.com/player/1", embed?.url)
    }

    @Test
    fun parser_htmlEntryPoints_reuseExistingRulesAndRefuseChallenges() {
        // A normal rendered page can legitimately include Cloudflare detection scripts.
        val withDetectionScript = detailHtml("Real Page Title 720p")
        val detail = CrestParser.parseDetailHtml(withDetectionScript, "$baseUrl/movie/real")
        assertNotNull(detail)
        assertEquals("Real Page Title", detail?.title)
        assertEquals(VideoQuality.Q720, detail?.quality)

        val challengeHtml = """
            <html><head><title>Just a moment...</title></head><body>
              <h1 class="entry-title">Challenge</h1>
              <a href="/nope" data-title="Nope"></a>
            </body></html>
        """.trimIndent()
        assertTrue(CrestParser.parseListingHtml(challengeHtml, "$baseUrl/").isEmpty())
        assertNull(CrestParser.parseDetailHtml(challengeHtml, "$baseUrl/movie/x"))
        assertTrue(CrestParser.parseVideoSourcesHtml(challengeHtml, "$baseUrl/movie/x").isEmpty())

        assertTrue(CrestParser.parseListingHtml("   ", "$baseUrl/").isEmpty())
        assertNull(CrestParser.parseDetailHtml("", "$baseUrl/movie/x"))
        assertTrue(CrestParser.parseVideoSourcesHtml("", "$baseUrl/movie/x").isEmpty())
    }

    // ---------- URL matching, expiration, limits ----------

    @Test
    fun find_matchesOnlyExactCanonicalUrlAndNeverSubstitutesUnrelatedSnapshots() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 5_000L })
        store.save("$baseUrl/movie/a", detailHtml("Movie A"))
        store.save("$baseUrl/?s=avatar", listingHtml("Avatar Result", "/avatar"))

        assertNotNull(store.find("$baseUrl/movie/a"))
        assertNotNull(store.find("$baseUrl/movie/a/"))
        assertNotNull(store.find("$baseUrl/movie/a#player"))
        assertNotNull(store.find("https://www.uncutmaza.cc/movie/a"))
        assertNotNull(store.find("$baseUrl/?s=avatar"))

        assertNull(store.find("$baseUrl/movie/b"))
        assertNull(store.find("$baseUrl/"))
        assertNull(store.find("$baseUrl/?s=other"))
        assertNull(store.find("$baseUrl/movie/a?extra=1"))
        assertNull(store.find("https://example.com/movie/a"))
        assertNull(store.find("javascript:alert(1)"))
        assertNull(store.find(null))
    }

    @Test
    fun snapshots_expireAfterPolicyWindowAndAreRemoved() {
        var now = 1_000_000L
        val storage = InMemoryStorage()
        val store = ImportedPagesStore(storage, clock = { now })
        store.save("$baseUrl/", listingHtml("Home Movie", "/home-movie"))
        assertEquals(1, storage.data.size)

        now += ImportedPagesStore.EXPIRATION_MILLIS
        assertNotNull("Snapshot should still be valid at the exact expiry boundary", store.find("$baseUrl/"))

        now += 1
        assertNull("Snapshot should expire after the policy window", store.find("$baseUrl/"))
        assertTrue("Expired snapshot should be deleted", storage.data.isEmpty())
    }

    @Test
    fun list_prunesExpiredEntriesAndReportsNewestFirst() {
        var now = 500_000L
        val store = ImportedPagesStore(InMemoryStorage(), clock = { now })
        store.save("$baseUrl/old", detailHtml("Old Movie"))
        now += 1_000L
        store.save("$baseUrl/new", detailHtml("New Movie"))

        val summaries = store.list()
        assertEquals(2, summaries.size)
        assertEquals("$baseUrl/new", summaries[0].url)
        assertEquals("$baseUrl/old", summaries[1].url)
        assertEquals(ImportedPageType.DETAIL, summaries[0].pageType)
        assertEquals("$baseUrl/new", store.lastImported()?.url)

        now += ImportedPagesStore.EXPIRATION_MILLIS + 1
        assertTrue(store.list().isEmpty())
        assertNull(store.lastImported())
    }

    @Test
    fun storageLimits_enforceCountEvictionAndHtmlSizeRejection() {
        var now = 100_000L
        val storage = InMemoryStorage()
        val store = ImportedPagesStore(storage, clock = { now })
        val total = ImportedPagesStore.MAX_SNAPSHOTS + 2
        for (i in 0 until total) {
            now += 1_000L
            val result = store.save("$baseUrl/movie/$i", detailHtml("Movie $i"))
            assertTrue(result is ImportSaveResult.Success)
        }

        val summaries = store.list()
        assertEquals(ImportedPagesStore.MAX_SNAPSHOTS, summaries.size)
        assertEquals(ImportedPagesStore.MAX_SNAPSHOTS, storage.data.size)
        assertEquals("$baseUrl/movie/${total - 1}", summaries.first().url)
        assertNull(store.find("$baseUrl/movie/0"))
        assertNull(store.find("$baseUrl/movie/1"))
        assertNotNull(store.find("$baseUrl/movie/${total - 1}"))

        val oversized = "<html><body>" + "x".repeat(ImportedPagesStore.MAX_HTML_CHARS) + "</body></html>"
        val rejected = store.save("$baseUrl/too-big", oversized)
        assertTrue(rejected is ImportSaveResult.Rejected)
        assertTrue((rejected as ImportSaveResult.Rejected).message.contains("too large", ignoreCase = true))
        assertNull(store.find("$baseUrl/too-big"))
    }

    @Test
    fun save_sameUrlAgainRefreshesSnapshotAndClearRemovesAll() {
        var now = 100L
        val store = ImportedPagesStore(InMemoryStorage(), clock = { now })
        store.save("$baseUrl/movie/a", detailHtml("First Title"))
        now = 200L
        store.save("$baseUrl/movie/a", detailHtml("Refreshed Title"))

        val snapshots = store.list()
        assertEquals(1, snapshots.size)
        assertEquals(200L, snapshots[0].importedAtMillis)
        assertEquals("Refreshed Title", CrestParser.parseDetailHtml(store.find("$baseUrl/movie/a")!!.html, "$baseUrl/movie/a")?.title)

        store.clear()
        assertTrue(store.list().isEmpty())
        assertNull(store.find("$baseUrl/movie/a"))
    }

    // ---------- Data source / provider integration ----------

    @Test
    fun dataSource_usesOnlyMatchingImportedSnapshotsWithoutNetworkRequests() = runBlocking {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50_000L })
        store.save("$baseUrl/", listingHtml("Home Movie 1080p", "/home-movie"))
        store.save("$baseUrl/?s=avatar", listingHtml("Avatar Result 720p", "/avatar-result"))
        store.save("$baseUrl/movie/sample", detailHtml("Download Sample Movie 1080p"))

        var transportCalls = 0
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                transportCalls++
                return HttpResponseSnapshot(url = url, statusCode = 500, body = "unexpected network call")
            }
        }
        val source = HtmlCrestDataSource(
            network = CrestNetwork(transport),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find
        )

        val home = source.fetchHomepage(1)
        assertTrue(home is CrestSourceResult.Success)
        val homeData = home as CrestSourceResult.Success
        assertEquals(1, homeData.data.size)
        assertEquals("Home Movie", homeData.data[0].title)
        assertTrue(homeData.diagnostic.message.contains("imported", ignoreCase = true))
        assertTrue(homeData.diagnostic.detail.orEmpty().contains("No live HTTP request", ignoreCase = true))

        val search = source.search("avatar")
        assertTrue(search is CrestSourceResult.Success)
        val searchData = search as CrestSourceResult.Success
        assertEquals(1, searchData.data.size)
        assertEquals("Avatar Result", searchData.data[0].title)
        assertTrue(searchData.diagnostic.detail.orEmpty().contains("manually", ignoreCase = true))

        val detail = source.fetchDetail("$baseUrl/movie/sample")
        assertTrue(detail is CrestSourceResult.Success)
        val detailData = detail as CrestSourceResult.Success
        assertEquals("Sample Movie", detailData.data.title)
        assertEquals("$baseUrl/poster.jpg", detailData.data.posterUrl)
        assertTrue(detailData.diagnostic.message.contains("Detail page", ignoreCase = true))

        val sources = source.fetchVideoSources("$baseUrl/movie/sample")
        assertTrue(sources is CrestSourceResult.Success)
        val sourceList = (sources as CrestSourceResult.Success).data
        assertEquals(2, sourceList.size)
        val direct = sourceList.first { it.kind == VideoSourceKind.DIRECT_VIDEO }
        assertEquals("https://cdn.example.com/movie-1080p.mp4", direct.url)
        assertEquals("$baseUrl/movie/sample", direct.referer)
        assertEquals(1, direct.subtitles.size)
        assertTrue(direct.headers.isEmpty())
        assertTrue(sourceList.none { it.headers.keys.any { key -> key.equals("Cookie", ignoreCase = true) } })

        // Ordinary media/network headers built by CrestNetwork never carry WebView cookies.
        val mediaHeaders = CrestNetwork.default().buildHeaders(
            url = "https://cdn.example.com/movie-1080p.mp4",
            referer = "$baseUrl/movie/sample"
        )
        assertEquals("$baseUrl/movie/sample", mediaHeaders["Referer"])
        assertFalse(mediaHeaders.keys.any { it.equals("Cookie", ignoreCase = true) })
        assertFalse(mediaHeaders.keys.any { it.equals("Authorization", ignoreCase = true) })

        assertEquals("No live network request should occur for matching snapshots", 0, transportCalls)
    }

    @Test
    fun dataSource_doesNotSubstituteUnrelatedSnapshotAndExplainsMissingImport() = runBlocking {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50_000L })
        store.save("$baseUrl/movie/a", detailHtml("Movie A"))

        val requestedUrls = mutableListOf<String>()
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                requestedUrls.add(url)
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 403,
                    contentType = "text/html",
                    body = "<html><body>blocked</body></html>",
                    headers = mapOf("CF-Mitigated" to "challenge")
                )
            }
        }
        val source = HtmlCrestDataSource(
            network = CrestNetwork(transport),
            baseUrl = baseUrl,
            importedSnapshotProvider = store::find
        )

        val otherDetail = source.fetchDetail("$baseUrl/movie/b")
        assertTrue(otherDetail is CrestSourceResult.Failure)
        val otherDiagnostic = (otherDetail as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.CHALLENGE_PAGE, otherDiagnostic.status)
        assertTrue(otherDiagnostic.detail.orEmpty().contains("No imported page snapshot matches", ignoreCase = true))
        assertTrue(otherDiagnostic.detail.orEmpty().contains("$baseUrl/movie/b"))

        val home = source.fetchHomepage(1)
        assertTrue(home is CrestSourceResult.Failure)
        assertEquals(AccessStatus.CHALLENGE_PAGE, (home as CrestSourceResult.Failure).diagnostic.status)

        val search = source.search("other")
        assertTrue(search is CrestSourceResult.Failure)
        assertEquals(AccessStatus.CHALLENGE_PAGE, (search as CrestSourceResult.Failure).diagnostic.status)

        val videoSources = source.fetchVideoSources("$baseUrl/movie/a")
        assertTrue(videoSources is CrestSourceResult.Success)
        assertEquals(
            listOf("$baseUrl/movie/b", "$baseUrl/", "$baseUrl/?s=other"),
            requestedUrls
        )
    }

    @Test
    fun dataSource_rejectsSnapshotWithoutDetailMetadataInsteadOfSuccessfulLoad() = runBlocking {
        // The store no longer accepts an unsupported detail page at import time.
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50_000L })
        val saved = store.save("$baseUrl/movie/odd", "<html><body><p>No title here</p></body></html>")
        assertTrue(saved is ImportSaveResult.Rejected)
        assertNull(store.find("$baseUrl/movie/odd"))

        // Defense in depth: even if an invalid snapshot reached the data source (for
        // example a legacy entry or synthetic provider), load must not succeed empty.
        val source = HtmlCrestDataSource(
            network = CrestNetwork(object : CrestHttpTransport {
                override suspend fun get(
                    url: String,
                    headers: Map<String, String>,
                    timeoutSeconds: Int,
                    allowRedirects: Boolean
                ): HttpResponseSnapshot = error("network must not be called")
            }),
            baseUrl = baseUrl,
            importedSnapshotProvider = { url ->
                if (url == "$baseUrl/movie/odd") {
                    ImportedPageSnapshot(
                        url = "$baseUrl/movie/odd",
                        html = "<html><body><p>No title here</p></body></html>",
                        importedAtMillis = 1L,
                        pageType = ImportedPageType.DETAIL
                    )
                } else {
                    null
                }
            }
        )

        val result = source.fetchDetail("$baseUrl/movie/odd")
        assertTrue(result is CrestSourceResult.Failure)
        val diagnostic = (result as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.PARSING_ERROR, diagnostic.status)
        assertTrue(diagnostic.message.contains("imported snapshot", ignoreCase = true))
    }

    @Test
    fun dataSourceSelector_passesSnapshotProviderToHtmlSource() = runBlocking {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 50_000L })
        store.save("$baseUrl/", listingHtml("Selected Snapshot Movie", "/snap"))

        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot = error("network must not be called")
        }
        val selected = CrestDataSourceSelector.select(
            network = CrestNetwork(transport),
            htmlBaseUrl = baseUrl,
            credentials = AuthorizedCredentials(),
            importedSnapshotProvider = store::find
        )
        assertEquals(DataSourceMode.ORIGINAL_HTML, selected.mode)
        val home = selected.fetchHomepage(1)
        assertTrue(home is CrestSourceResult.Success)
        assertEquals("Selected Snapshot Movie", (home as CrestSourceResult.Success).data.first().title)
    }

    @Test
    fun globalObject_initializedWithTestStoreDelegatesSaveFindListClear() {
        val store = ImportedPagesStore(InMemoryStorage(), clock = { 77_000L })
        CrestImportedPages.initForTest(store)
        try {
            val saved = CrestImportedPages.save("$baseUrl/", listingHtml("Global Movie", "/global"))
            assertTrue(saved is ImportSaveResult.Success)
            assertEquals("Global Movie", CrestParser.parseListingHtml(CrestImportedPages.find("$baseUrl/")!!.html, "$baseUrl/").first().title)
            assertEquals(1, CrestImportedPages.list().size)
            assertEquals("$baseUrl/", CrestImportedPages.lastImported()?.url)

            CrestImportedPages.clear()
            assertNull(CrestImportedPages.find("$baseUrl/"))
            assertTrue(CrestImportedPages.list().isEmpty())
        } finally {
            CrestImportedPages.initForTest(null)
        }
        assertNull(CrestImportedPages.find("$baseUrl/"))
    }
}
