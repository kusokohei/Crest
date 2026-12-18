package com.crest

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

class CrestProvider : MainAPI() {
    override var mainUrl = "https://uncutmaza.cc"
    override var name = "Crest"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf(
        "$mainUrl/" to "Latest Videos"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page"
        val document = app.get(pageUrl).document
        val items = CrestParser.parseListing(document, mainUrl)
        return newHomePageResponse(
            name = request.name,
            list = items.map { it.toSearchResponse() },
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val searchUrl = CrestParser.buildSearchUrl(query, mainUrl) ?: return emptyList()
        val document = app.get(searchUrl).document
        return CrestParser.parseListing(document, mainUrl).map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val absoluteUrl = CrestParser.normalizeUrl(url, mainUrl) ?: return null
        val document = app.get(absoluteUrl).document
        val detail = CrestParser.parseDetail(document, absoluteUrl) ?: return null

        return newMovieLoadResponse(
            name = detail.title,
            url = detail.url,
            type = TvType.Movie,
            dataUrl = detail.url
        ) {
            posterUrl = detail.posterUrl
            plot = detail.plot
            year = detail.year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = CrestParser.normalizeUrl(data, mainUrl) ?: return false
        val document = app.get(pageUrl).document
        val sources = CrestParser.parseVideoSources(document, pageUrl)
        if (sources.isEmpty()) return false

        var foundAny = false
        for (source in sources) {
            when (source.kind) {
                VideoSourceKind.DIRECT_VIDEO -> {
                    val linkType = detectLinkType(source)
                    val link = newExtractorLink(
                        source = name,
                        name = name,
                        url = source.url,
                        type = linkType
                    ) {
                        referer = "$mainUrl/"
                        quality = Qualities.Unknown.value
                    }
                    callback(link)
                    foundAny = true
                }

                VideoSourceKind.IFRAME_EMBED -> {
                    if (loadExtractor(source.url, "$mainUrl/", subtitleCallback, callback)) {
                        foundAny = true
                    }
                }
            }
        }
        return foundAny
    }

    private fun ParsedItem.toSearchResponse(): SearchResponse {
        return newMovieSearchResponse(
            name = title,
            url = url,
            type = TvType.Movie
        ) {
            posterUrl = this@toSearchResponse.posterUrl
        }
    }

    private fun detectLinkType(source: ParsedVideoSource): ExtractorLinkType {
        val lowerUrl = source.url.lowercase()
        val lowerMime = source.mimeType?.lowercase().orEmpty()
        return if (lowerUrl.contains(".m3u8") || lowerMime.contains("mpegurl")) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }
    }
}
