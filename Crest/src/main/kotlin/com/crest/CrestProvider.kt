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
        CrestHomepage.homepageUrl(mainUrl) to CrestHomepage.PAGE_NAME
    )

    private val dataSource: CrestDataSource
        get() = CrestDataSourceSelector.select(
            network = network,
            htmlBaseUrl = mainUrl,
            credentials = CrestSettings.readCredentials(),
            importedSnapshotProvider = importedSnapshotProvider
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // CloudStream passes the MainPageRequest.data declared in mainPage. Only the
        // canonical root homepage (with or without a trailing slash) may populate Latest
        // Videos; a detail or search URL in request.data is rejected explicitly.
        val requestedUrl = request.data.trim()
        if (page < 1 || !CrestHomepage.isHomepageRequestUrl(requestedUrl, mainUrl)) {
            val safeUrl = CrestAccessDiagnostics.redactSecrets(requestedUrl)
            val diagnostic = DiagnosticResult(
                status = AccessStatus.INVALID_URL,
                message = "Homepage request rejected: \"$safeUrl\" is not the UncutMaza homepage URL " +
                    "(${CrestHomepage.HOMEPAGE_URL}).",
                detail = "Crest only maps the homepage listing to Latest Videos. Detail or search URLs " +
                    "cannot be used as a homepage request.",
                url = safeUrl
            )
            CrestSettings.setLastStatus(diagnostic)
            throw ErrorLoadingException(diagnostic.message)
        }

        return when (val result = dataSource.fetchHomepage(page)) {
            is CrestSourceResult.Success -> {
                if (result.data.isEmpty()) {
                    // Never present a successful but empty homepage; surface a diagnostic instead.
                    val diagnostic = DiagnosticResult(
                        status = AccessStatus.PARSING_ERROR,
                        message = CrestHomepage.IMPORTED_HOMEPAGE_NO_CARDS_MESSAGE,
                        detail = CrestHomepage.HOMEPAGE_MISSING_MESSAGE,
                        url = result.diagnostic.url,
                        fromSnapshot = result.diagnostic.fromSnapshot
                    )
                    CrestSettings.setLastStatus(diagnostic)
                    throw ErrorLoadingException(diagnostic.message)
                }
                val cards = CrestHomepage.mapHomepageItems(result.data, mainUrl)
                if (cards.isEmpty()) {
                    // The listing had parsed cards, but none could be mapped to valid
                    // CloudStream items. Report this distinctly instead of an empty response.
                    val diagnostic = DiagnosticResult(
                        status = AccessStatus.PARSING_ERROR,
                        message = CrestHomepage.MAPPING_EMPTY_MESSAGE,
                        detail = "The homepage listing contained ${result.data.size} parsed card(s), but " +
                            "none had a valid non-empty title and detail URL for CloudStream.",
                        url = result.diagnostic.url,
                        fromSnapshot = result.diagnostic.fromSnapshot
                    )
                    CrestSettings.setLastStatus(diagnostic)
                    throw ErrorLoadingException(diagnostic.message)
                }
                CrestSettings.setLastStatus(result.diagnostic)
                return newHomePageResponse(
                    name = request.name.ifBlank { CrestHomepage.PAGE_NAME },
                    list = cards.map { it.toSearchResponse() },
                    // Crest has no verified pagination for the imported homepage snapshot,
                    // so it never advertises a next page it cannot actually serve.
                    hasNext = false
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

    private fun CrestHomepageCard.toSearchResponse(): SearchResponse {
        return newMovieSearchResponse(
            name = name,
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
        const val DEFAULT_MAIN_URL = CrestHomepage.DEFAULT_MAIN_URL
    }
}
