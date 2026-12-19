package com.crest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ported from the captured Uncutmaza extension parser tests. Runs against the real
 * fixtures captured from uncutmaza.cc so listing, pagination, detail metadata, related
 * videos, stream extraction and blocked-page guards stay faithful to the site.
 */
class CrestUncutmazaParserTest {
    private val baseUrl = "https://uncutmaza.cc"

    private fun fixture(name: String): String =
        CrestUncutmazaParserTest::class.java.getResourceAsStream("/fixtures/$name")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Missing fixture: $name")

    @Test
    fun homeListingUsesOnlyVideoCardsAndSkipsCarouselClones() {
        val items = CrestParser.parseListingHtml(fixture("home.html"), "$baseUrl/")

        assertEquals(20, items.size)
        assertEquals(20, items.map { it.url }.distinct().size)
        val first = items.first()
        assertEquals(
            "https://uncutmaza.cc/indian-bhabhi-fuck-by-bbc-dick-2026-hindi-uncut-porn-video",
            first.url
        )
        assertEquals("Indian Bhabhi Fuck by Bbc Dick 2026 Hindi Uncut Porn Video", first.title)
        assertEquals(
            "https://uncutmaza.cc/wp-content/uploads/2026/12/indian-bhabhi-fuck-by-bbc-dick-1.webp",
            first.posterUrl
        )
        assertTrue(first.isHd)
        assertTrue(items.all { it.url.startsWith("https://uncutmaza.cc/") })
        assertTrue(items.all { !it.title.isBlank() && !it.url.contains("/category/") && !it.url.contains("/tag/") })
    }

    @Test
    fun tagListingAndPaginationMatchCapture() {
        val html = fixture("tag-page.html")
        val items = CrestParser.parseListingHtml(html, "$baseUrl/tag/2026-hindi-sex-video")

        assertEquals(20, items.size)
        assertEquals("Indian Bhabhi Fuck by Bbc Dick 2026 Hindi Uncut Porn Video", items.first().title)
        assertTrue(CrestParser.hasNextPage(html, 1, baseUrl))
        assertFalse(CrestParser.hasNextPage(html, 99, baseUrl))
    }

    @Test
    fun detailParsesMetadataTagsRelatedVideosAndSingleStream() {
        val pageUrl = "https://uncutmaza.cc/cute-college-teenager-fucked-2026-niksindian-uncut-porn-video"
        val detail = CrestParser.parseDetailHtml(fixture("detail.html"), pageUrl)
        assertNotNull(detail)
        detail!!

        assertEquals("Cute College Teenager Fucked 2026 Niksindian Uncut Porn Video", detail.title)
        assertEquals(
            "https://uncutmaza.cc/wp-content/uploads/2026/05/Niks-indian-Cute-College-Teen-Fucked-Hard-By-Step-Bro.webp",
            detail.posterUrl
        )
        assertTrue(detail.plot!!.startsWith("Watch Now Cute College Teenager"))
        assertEquals(2026, detail.year)
        assertEquals(71, detail.durationMinutes)
        assertTrue(detail.tags.contains("Niks Indian Porn"))
        assertTrue(detail.tags.contains("Hindi Short Film"))
        assertTrue(detail.tags.contains("Hindi Uncut Films"))
        assertTrue(detail.tags.size <= 15)
        assertTrue(detail.tags.all { it.isNotBlank() })

        assertEquals(8, detail.recommendations.size)
        assertTrue(detail.recommendations.none { it.url == pageUrl })
        assertEquals(8, detail.recommendations.map { it.url }.distinct().size)

        val streams = detail.sources.filter { it.kind == VideoSourceKind.DIRECT_VIDEO }
        assertEquals(
            listOf("https://cdn2.ixifile.xyz/4/Niks%20indian%20-%20Cute%20College%20Teen%20Fucked%20Hard%20By%20Step%20Bro.mp4"),
            streams.map { it.url }
        )
        assertFalse(streams.first().url.contains(".m3u8"))
        assertTrue(detail.embeds.isEmpty())
    }

    @Test
    fun secondDetailParsesItsOwnStreamAndDuration() {
        val pageUrl = "https://uncutmaza.cc/madhuram-bts-2026-bablutv-malayalam-hot-porn-video"
        val detail = CrestParser.parseDetailHtml(fixture("detail-2.html"), pageUrl)
        assertNotNull(detail)
        detail!!

        assertEquals("Madhuram BTS 2026 Bablutv Malayalam Hot Porn Video", detail.title)
        assertEquals(2026, detail.year)
        assertEquals(11, detail.durationMinutes)
        assertEquals(
            "https://uncutmaza.cc/wp-content/uploads/2026/12/MADHURAM-BTS-Bablutv-2.webp",
            detail.posterUrl
        )
        assertEquals(8, detail.recommendations.size)
        assertEquals(
            listOf("https://cdn2.ixifile.xyz/5/MADHURAM%20BTS%20Bablutv.mp4"),
            detail.sources.filter { it.kind == VideoSourceKind.DIRECT_VIDEO }.map { it.url }
        )
    }

    @Test
    fun notFoundPageIsRejected() {
        val html = fixture("not-found.html")
        assertNull(
            CrestParser.parseDetailHtml(
                html,
                "https://uncutmaza.cc/madhuram-bts-2026-bablutv-malayalam-hot-porn-video-2"
            )
        )
        assertTrue(CrestParser.parseListingHtml(html, "$baseUrl/").isEmpty())
    }

    @Test
    fun srcdocAndEmbedsAreParsedWhileChallengeAndBlankVideoAreIgnored() {
        val html = """
            <html><head>
            <meta itemprop="contentUrl" content="https://cdn.example.com/video.mp4">
            </head><body>
            <iframe src="https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/g/orchestrate/x"></iframe>
            <iframe src="https://streamtape.com/e/abc"></iframe>
            <iframe data-src="/embed/xyz"></iframe>
            <iframe srcdoc="&lt;video controls&gt;&lt;source src=&quot;/media/clip.mp4&quot; type=&quot;video/mp4&quot;&gt;&lt;/video&gt;"></iframe>
            <script>var ad = "https://cdn.fluidplayer.com/static/blank.mp4";</script>
            </body></html>
        """.trimIndent()
        val pageUrl = "https://uncutmaza.cc/watch/slug"

        assertEquals(
            listOf(
                "https://cdn.example.com/video.mp4",
                "https://uncutmaza.cc/media/clip.mp4"
            ),
            CrestParser.parseDirectStreams(html, pageUrl).map { it.url }
        )
        assertEquals(
            listOf(
                "https://streamtape.com/e/abc",
                "https://uncutmaza.cc/embed/xyz"
            ),
            CrestParser.parseEmbeds(html, pageUrl).map { it.url }
        )
    }

    @Test
    fun onlyAdOrBlankVideoProducesNoStreams() {
        val html = """
            <html><body>
            <script>
              var preRoll = "https://cdn.fluidplayer.com/static/blank.mp4";
              var ad = "https://s.magsrv.com/ads/promo.mp4";
            </script>
            <iframe src="https://challenges.cloudflare.com/turnstile"></iframe>
            </body></html>
        """.trimIndent()
        assertTrue(CrestParser.parseDirectStreams(html, "https://uncutmaza.cc/watch/slug").isEmpty())
        assertTrue(CrestParser.parseEmbeds(html, "https://uncutmaza.cc/watch/slug").isEmpty())
    }

    @Test
    fun isoDurationAndUrlResolution() {
        assertEquals(71, CrestParser.parseIsoDurationMinutes("P0DT1H11M41S"))
        assertEquals(11, CrestParser.parseIsoDurationMinutes("P0DT0H11M33S"))
        assertEquals(1440, CrestParser.parseIsoDurationMinutes("P1DT0H0M0S"))
        assertNull(CrestParser.parseIsoDurationMinutes(null))
        assertEquals(
            "https://uncutmaza.cc/tag/2026-hindi-sex-video/page/2",
            CrestParser.resolveUrl(
                "https://uncutmaza.cc/tag/2026-hindi-sex-video",
                "/tag/2026-hindi-sex-video/page/2"
            )
        )
        assertNull(CrestParser.resolveUrl("https://uncutmaza.cc/", "data:image/svg+xml,%3Csvg%3E"))
    }
}
