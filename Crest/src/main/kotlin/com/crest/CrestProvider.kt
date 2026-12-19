package com.crest

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

class CrestProvider(
    private val network: CrestNetwork = CrestNetwork.default(),
    private val importedSnapshotProvider: (String) -> ImportedPageSnapshot? = { url -> CrestImportedPages.find(url) }
) : MainAPI() {
    override var mainUrl = DEFAULT_MAIN_URL
    override var name = "Crest"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf(
        "$mainUrl/" to "Latest Videos"
    )

    private val dataSource: CrestDataSource
        get() = CrestDataSourceSelector.select(
            network = network,
            htmlBaseUrl = mainUrl,
            credentials = CrestSettings.readCredentials(),
            importedSnapshotProvider = importedSnapshotProvider
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return when (val result = dataSource.fetchHomepage(page)) {
            is CrestSourceResult.Success -> {
                CrestSettings.setLastStatus(result.diagnostic)
                if (result.data.isEmpty()) {
                    // Never present a successful but empty homepage; surface a diagnostic instead.
                    throw ErrorLoadingException(
                        "No video listing cards were found on the homepage. Open Crest Settings → " +
                            "Website Browser, wait for the homepage to load, and press Import Current Page."
                    )
                }
                newHomePageResponse(
                    name = request.name,
                    list = result.data.map { it.toSearchResponse() },
                    hasNext = result.data.isNotEmpty()
                )
            }

            is CrestSourceResult.Failure -> {
                CrestSettings.setLastStatus(result.diagnostic)
                throw ErrorLoadingException(result.diagnostic.message)
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return when (val result = dataSource.search(query)) {
            is CrestSourceResult.Success -> {
                CrestSettings.setLastStatus(result.diagnostic)
                result.data.map { it.toSearchResponse() }
            }

            is CrestSourceResult.Failure -> {
                CrestSettings.setLastStatus(result.diagnostic)
                emptyList()
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return when (val result = dataSource.fetchDetail(url)) {
            is CrestSourceResult.Success -> {
                CrestSettings.setLastStatus(result.diagnostic)
                val detail = result.data
                newMovieLoadResponse(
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

            is CrestSourceResult.Failure -> {
                CrestSettings.setLastStatus(result.diagnostic)
                null
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val result = dataSource.fetchVideoSources(data)
        val sources = when (result) {
            is CrestSourceResult.Success -> {
                CrestSettings.setLastStatus(result.diagnostic)
                result.data
            }

            is CrestSourceResult.Failure -> {
                CrestSettings.setLastStatus(result.diagnostic)
                return false
            }
        }

        if (sources.isEmpty()) return false

        var foundAny = false
        for (source in sources) {
            // Emit only subtitles that were actually present as <track> data on the page.
            for (subtitle in source.subtitles) {
                subtitleCallback(newSubtitleFile(subtitle.lang, subtitle.url))
            }

            when (source.kind) {
                VideoSourceKind.DIRECT_VIDEO -> {
                    val linkType = detectLinkType(source)
                    val link = newExtractorLink(
                        source = name,
                        name = name,
                        url = source.url,
                        type = linkType
                    ) {
                        referer = source.referer ?: "$mainUrl/"
                        quality = source.quality?.height ?: Qualities.Unknown.value
                        headers = source.headers
                    }
                    callback(link)
                    foundAny = true
                }

                VideoSourceKind.IFRAME_EMBED -> {
                    // Let CloudStream's extractors resolve iframe embeds; do not treat an
                    // iframe URL as a direct video file. Returned links keep their own
                    // referer, headers, quality, and link type.
                    val resolved = loadExtractor(
                        source.url,
                        source.referer ?: "$mainUrl/",
                        subtitleCallback,
                        callback
                    )
                    if (resolved) foundAny = true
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
            quality = this@toSearchResponse.quality?.let { toSearchQuality(it) }
        }
    }

    private fun toSearchQuality(quality: VideoQuality): SearchQuality {
        return when (quality) {
            VideoQuality.Q2160 -> SearchQuality.FourK
            VideoQuality.Q1440 -> SearchQuality.HD
            VideoQuality.Q1080 -> SearchQuality.HD
            VideoQuality.Q720 -> SearchQuality.SD
            VideoQuality.Q480 -> SearchQuality.SD
            VideoQuality.Q360 -> SearchQuality.SD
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

    companion object {
        const val DEFAULT_MAIN_URL = "https://uncutmaza.cc"
    }
}
