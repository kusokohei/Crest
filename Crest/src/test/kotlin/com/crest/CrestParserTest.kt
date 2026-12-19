package com.crest

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrestParserTest {
    private val baseUrl = "https://uncutmaza.cc"

    @Test
    fun buildSearchUrl_encodesQueryCorrectly() {
        assertEquals(
            "https://uncutmaza.cc/?s=test",
            CrestParser.buildSearchUrl("test", baseUrl)
        )
        assertEquals(
            "https://uncutmaza.cc/?s=hello+world%26more",
            CrestParser.buildSearchUrl("  hello world&more  ", baseUrl)
        )
        assertNull(CrestParser.buildSearchUrl("   ", baseUrl))
    }

    @Test
    fun normalizeUrl_resolvesRelativeAndRejectsUnsafeSchemes() {
        assertEquals(
            "https://uncutmaza.cc/page/387",
            CrestParser.normalizeUrl("/page/387", baseUrl)
        )
        assertEquals(
            "https://cdn.example.com/thumb.jpg",
            CrestParser.normalizeUrl("//cdn.example.com/thumb.jpg", baseUrl)
        )
        assertEquals(
            "https://example.com/item/1",
            CrestParser.normalizeUrl("https://example.com/item/1", baseUrl)
        )
        assertNull(CrestParser.normalizeUrl("", baseUrl))
        assertNull(CrestParser.normalizeUrl(null, baseUrl))
        assertNull(CrestParser.normalizeUrl("javascript:void(0)", baseUrl))
        assertNull(CrestParser.normalizeUrl("about:blank", baseUrl))
        assertNull(CrestParser.normalizeUrl("data:image/svg+xml;base64,PHN2Zz4=", baseUrl))
    }

    @Test
    fun parseListing_extractsVerifiedCardFieldsAndLazyThumb() {
        val html = """
            <html><body>
              <a href="/sample-video-one" data-title="Sample Video One" title="Sample Video One">
                <div class="post-thumbnail">
                  <div class="post-thumbnail-container">
                    <img class="video-main-thumb"
                         src="data:image/svg+xml;base64,PHN2Zz4="
                         data-lazy-src="/images/sample-one.jpg"
                         alt="Sample Video One">
                  </div>
                  <div class="video-overlay"></div>
                  <span class="hd-video">HD</span>
                  <span class="views">18K</span>
                  <span class="duration">23:22</span>
                </div>
                <div class="rating-bar">
                  <div class="rating-bar-meter" style="width:78%"></div>
                  <span>78%</span>
                </div>
                <header class="entry-header">
                  <span>Fallback Title One</span>
                </header>
              </a>
            </body></html>
        """.trimIndent()

        val items = CrestParser.parseListing(Jsoup.parse(html, baseUrl), baseUrl)
        assertEquals(1, items.size)
        val item = items.first()
        assertEquals("Sample Video One", item.title)
        assertEquals("https://uncutmaza.cc/sample-video-one", item.url)
        assertEquals("https://uncutmaza.cc/images/sample-one.jpg", item.posterUrl)
        assertEquals("23:22", item.duration)
        assertEquals("18K", item.views)
        assertEquals("78%", item.rating)
        assertTrue(item.isHd)
    }

    @Test
    fun parseListing_handlesTitleFallbackDeduplicationAndIncompleteCards() {
        val html = """
            <html><body>
              <!-- Title fallback via .entry-header span, thumbnail via data-src -->
              <a href="/video-a" data-title="">
                <img class="video-main-thumb" src="data:image/svg+xml,placeholder" data-src="https://img.example.com/a.jpg">
                <header class="entry-header"><span>Video A</span></header>
              </a>
              <!-- Duplicate URL should be ignored -->
              <a href="https://uncutmaza.cc/video-a" data-title="Video A Duplicate"></a>
              <!-- Missing href should be skipped -->
              <a data-title="No Link Video"></a>
              <!-- Missing title completely should be skipped -->
              <a href="/no-title" data-title=""></a>
            </body></html>
        """.trimIndent()

        val items = CrestParser.parseListing(Jsoup.parse(html, baseUrl), baseUrl)
        assertEquals(1, items.size)
        assertEquals("Video A", items[0].title)
        assertEquals("https://uncutmaza.cc/video-a", items[0].url)
        assertEquals("https://img.example.com/a.jpg", items[0].posterUrl)
        assertFalse(items[0].isHd)
    }

    @Test
    fun parseListing_rejectsSvgPlaceholderWhenNoLazyAttrExists() {
        val html = """
            <html><body>
              <a href="/svg-only" data-title="SVG Only">
                <img class="video-main-thumb" src="data:image/svg+xml;charset=utf-8,%3Csvg%3E">
              </a>
            </body></html>
        """.trimIndent()

        val items = CrestParser.parseListing(Jsoup.parse(html, baseUrl), baseUrl)
        assertEquals(1, items.size)
        assertNull(items[0].posterUrl)
    }

    @Test
    fun parseDetail_prefersOpenGraphImageAndExtractsDescription() {
        val html = """
            <html>
              <head>
                <meta property="og:image" content="https://img.example.com/og-poster.jpg">
                <meta name="description" content="Sample description text.">
              </head>
              <body>
                <h1 class="entry-title">Sample Detail Title</h1>
                <img class="video-main-thumb" src="data:image/svg+xml;base64,PHN2Zz4=">
              </body>
            </html>
        """.trimIndent()

        val detail = CrestParser.parseDetail(
            Jsoup.parse(html, baseUrl),
            "$baseUrl/sample-detail"
        )
        assertEquals("Sample Detail Title", detail?.title)
        assertEquals("https://img.example.com/og-poster.jpg", detail?.posterUrl)
        assertEquals("Sample description text.", detail?.plot)
        assertTrue(detail?.sources.orEmpty().isEmpty())
    }

    @Test
    fun parseDetail_fallsBackToVideoPosterAndHandlesMissingMetadata() {
        val html = """
            <html><body>
              <h1 class="entry-title">Fallback Poster Video</h1>
              <video class="js-fluid-player" poster="/posters/fallback.jpg" src="https://cdn.example.com/v1.mp4"></video>
            </body></html>
        """.trimIndent()

        val detail = CrestParser.parseDetail(
            Jsoup.parse(html, baseUrl),
            "$baseUrl/fallback-poster"
        )
        assertEquals("Fallback Poster Video", detail?.title)
        assertEquals("https://uncutmaza.cc/posters/fallback.jpg", detail?.posterUrl)
        assertNull(detail?.plot)
        assertEquals(1, detail?.sources?.size)
        assertEquals("https://cdn.example.com/v1.mp4", detail?.sources?.first()?.url)
    }

    @Test
    fun parseVideoSources_detectsVideoSourceIframeAndIgnoresAdOverlay() {
        val html = """
            <html><body>
              <div class="wps-player__happy-inside">
                <button class="wps-player__happy-inside-btn-close">X</button>
                <iframe src="https://ads.example.com/banner"></iframe>
                <video src="https://ads.example.com/preroll.mp4"></video>
              </div>
              <video class="js-fluid-player paused" id="video" src="https://cdn.example.com/main.mp4">
                <source src="https://cdn.example.com/main.mp4" type="video/mp4">
                <source src="https://cdn.example.com/alt.m3u8" type="application/x-mpegURL">
              </video>
              <iframe src="https://embed.example.com/player/123"></iframe>
              <iframe src="about:blank"></iframe>
            </body></html>
        """.trimIndent()

        val sources = CrestParser.parseVideoSources(Jsoup.parse(html, baseUrl), baseUrl)
        assertEquals(3, sources.size)
        assertEquals("https://cdn.example.com/main.mp4", sources[0].url)
        assertEquals(VideoSourceKind.DIRECT_VIDEO, sources[0].kind)
        assertEquals("https://cdn.example.com/alt.m3u8", sources[1].url)
        assertEquals(VideoSourceKind.DIRECT_VIDEO, sources[1].kind)
        assertEquals("application/x-mpegURL", sources[1].mimeType)
        assertEquals("https://embed.example.com/player/123", sources[2].url)
        assertEquals(VideoSourceKind.IFRAME_EMBED, sources[2].kind)
    }

    @Test
    fun parseListingAndDetail_handleEmptyHtmlSafely() {
        val doc = Jsoup.parse("<html><body></body></html>", baseUrl)
        assertTrue(CrestParser.parseListing(doc, baseUrl).isEmpty())
        assertNull(CrestParser.parseDetail(doc, "$baseUrl/item/1"))
    }

    @Test
    fun parseListing_normalizesTitlesAndExtractsSeasonYearQuality() {
        val html = """
            <html><body>
              <a href="/series-one" data-title="Download Series One Season 1 1080p WEB-DL x264"></a>
              <a href="/movie-2024" data-title="Movie Name (2024) [720p]"></a>
              <a href="https://external.example/sample" data-title="External Sample 4K"></a>
            </body></html>
        """.trimIndent()

        val items = CrestParser.parseListing(Jsoup.parse(html, baseUrl), baseUrl)
        assertEquals(3, items.size)

        assertEquals("Series One • S1", items[0].title)
        assertEquals("S1", items[0].season)
        assertEquals(VideoQuality.Q1080, items[0].quality)

        assertEquals("Movie Name (2024)", items[1].title)
        assertEquals(2024, items[1].year)
        assertEquals(VideoQuality.Q720, items[1].quality)

        assertEquals("External Sample", items[2].title)
        assertEquals(VideoQuality.Q2160, items[2].quality)
        assertEquals("https://external.example/sample", items[2].url)
    }

    @Test
    fun parseListing_thumbnailPriorityPrefersLazyThenDataSrcThenSrc() {
        val html = """
            <html><body>
              <a href="/lazy" data-title="Lazy">
                <img class="video-main-thumb" src="/src.jpg" data-src="/data-src.jpg" data-lazy-src="/lazy.jpg">
              </a>
              <a href="/data-src" data-title="Data Src">
                <img class="video-main-thumb" src="/src2.jpg" data-src="/data-src2.jpg">
              </a>
              <a href="/src" data-title="Src">
                <img class="video-main-thumb" src="/src3.jpg">
              </a>
            </body></html>
        """.trimIndent()

        val items = CrestParser.parseListing(Jsoup.parse(html, baseUrl), baseUrl)
        assertEquals("https://uncutmaza.cc/lazy.jpg", items[0].posterUrl)
        assertEquals("https://uncutmaza.cc/data-src2.jpg", items[1].posterUrl)
        assertEquals("https://uncutmaza.cc/src3.jpg", items[2].posterUrl)
    }

    @Test
    fun parseDetail_normalizesTitleAndExtractsYearAndMetadataFallbacks() {
        val html = """
            <html>
              <head>
                <meta name="description" content="Detail description.">
              </head>
              <body>
                <h1 class="entry-title">Download Sample Show Season 2 (2023) 1080p</h1>
                <img class="video-main-thumb" src="/poster.jpg">
              </body>
            </html>
        """.trimIndent()

        val detail = CrestParser.parseDetail(Jsoup.parse(html, baseUrl), "$baseUrl/show")
        assertEquals("Sample Show • S2", detail?.title)
        assertEquals(2023, detail?.year)
        assertEquals("S2", detail?.season)
        assertEquals("https://uncutmaza.cc/poster.jpg", detail?.posterUrl)
        assertEquals("Detail description.", detail?.plot)
    }

    @Test
    fun parseVideoSources_collectsQualityRefererSubtitlesAndDeduplicates() {
        val html = """
            <html><body>
              <div class="wps-player__happy-inside">
                <iframe src="https://ads.example.com/banner"></iframe>
                <video src="https://ads.example.com/preroll.mp4"></video>
              </div>
              <video class="js-fluid-player" poster="/poster.jpg">
                <source src="https://cdn.example.com/movie-1080p.mp4" type="video/mp4" label="1080p">
                <source src="https://cdn.example.com/movie-1080p.mp4" type="video/mp4">
                <source src="https://cdn.example.com/movie-720p.mp4" type="video/mp4" res="720">
                <source src="https://cdn.example.com/stream.m3u8" type="application/x-mpegURL">
                <track kind="subtitles" src="/subs/en.vtt" srclang="en" label="English">
                <track kind="subtitles" src="https://subs.example.com/es.vtt" srclang="es">
                <track kind="subtitles" src="data:text/vtt;base64,AAA">
                <track kind="thumbnails" src="/thumbs.vtt">
              </video>
              <iframe src="https://embed.example.com/player/1"></iframe>
            </body></html>
        """.trimIndent()

        val pageUrl = "$baseUrl/watch/sample"
        val sources = CrestParser.parseVideoSources(Jsoup.parse(html, pageUrl), pageUrl)

        val direct = sources.filter { it.kind == VideoSourceKind.DIRECT_VIDEO }
        assertEquals(3, direct.size)
        assertEquals("https://cdn.example.com/movie-1080p.mp4", direct[0].url)
        assertEquals(VideoQuality.Q1080, direct[0].quality)
        assertEquals(pageUrl, direct[0].referer)
        assertEquals(2, direct[0].subtitles.size)
        assertEquals("https://uncutmaza.cc/subs/en.vtt", direct[0].subtitles[0].url)
        assertEquals("en", direct[0].subtitles[0].lang)
        assertEquals("English", direct[0].subtitles[0].label)
        assertEquals("https://subs.example.com/es.vtt", direct[0].subtitles[1].url)
        assertEquals("es", direct[0].subtitles[1].lang)

        assertEquals("https://cdn.example.com/movie-720p.mp4", direct[1].url)
        assertEquals(VideoQuality.Q720, direct[1].quality)

        assertEquals("https://cdn.example.com/stream.m3u8", direct[2].url)
        assertEquals("application/x-mpegURL", direct[2].mimeType)
        assertNull(direct[2].quality)

        val embeds = sources.filter { it.kind == VideoSourceKind.IFRAME_EMBED }
        assertEquals(1, embeds.size)
        assertEquals("https://embed.example.com/player/1", embeds[0].url)
        assertEquals(pageUrl, embeds[0].referer)
    }

    @Test
    fun parseListingAndDetailRefuseChallengeHtml() {
        val html = """
            <html>
              <head><title>Just a moment...</title></head>
              <body>
                <h1 class="entry-title">Challenge</h1>
                <a href="/should-not-parse" data-title="Should Not Parse"></a>
                <iframe src="https://challenge.example/verify"></iframe>
              </body>
            </html>
        """.trimIndent()
        val doc = Jsoup.parse(html, baseUrl)

        assertTrue(CrestParser.looksLikeChallengePage(doc))
        assertTrue(CrestParser.parseListing(doc, baseUrl).isEmpty())
        assertNull(CrestParser.parseDetail(doc, "$baseUrl/item"))
        assertTrue(CrestParser.parseVideoSources(doc, baseUrl).isEmpty())
    }
}
