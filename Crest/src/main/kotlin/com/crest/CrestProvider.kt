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
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import kotlin.coroutines.cancellation.CancellationException

class CrestProvider(
    private val network: CrestNetwork = CrestNetwork.default(),
    private val importedSnapshotProvider: (String) -> ImportedPageSnapshot? = { url -> CrestImportedPages.find(url) }
) : MainAPI() {
    override var mainUrl = DEFAULT_MAIN_URL
    override var name = "Crest"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)
    override val mainPage = mainPageOf(
        *CrestHomepage.SECTIONS.map { section ->
            CrestHomepage.sectionUrl(section.path, mainUrl) to section.name
        }.toTypedArray()
    )

    private val dataSource: CrestDataSource
        get() = CrestDataSourceSelector.select(
            network = network,
            htmlBaseUrl = mainUrl,
            credentials = CrestSettings.readCredentials(),
            importedSnapshotProvider = importedSnapshotProvider
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // Only the seven registered UncutMaza section URLs (root, tag and category
        // listings) may populate mainPage sections. Detail, search, paginated, foreign,
        // or non-HTTP URLs in request.data are rejected explicitly.
        val requestedUrl = request.data.trim()
        val sectionPath = CrestHomepage.sectionPathForUrl(requestedUrl, mainUrl)
        if (page < 1 || sectionPath == null) {
            val safeUrl = CrestAccessDiagnostics.redactSecrets(requestedUrl)
            val diagnostic = DiagnosticResult(
                status = AccessStatus.INVALID_URL,
                message = "Homepage request rejected: \"$safeUrl\" is not a registered UncutMaza section URL.",
                detail = "Crest maps only the seven homepage sections declared in mainPage " +
                    "(Latest Videos, 2026 Hindi Sex Video, Hindi Hot Web Series, Porn Web Series, " +
                    "Hindi Uncut Films, Ullu Originals Web Series, Niks Indian Porn). Detail or " +
                    "search URLs cannot be used as a homepage request.",
                url = safeUrl
            )
            CrestSettings.setLastStatus(diagnostic)
            throw ErrorLoadingException(diagnostic.message)
        }

        val sectionUrl = CrestHomepage.sectionUrl(sectionPath, mainUrl)
        return when (val result = dataSource.fetchListing(sectionUrl, page)) {
            is CrestSourceResult.Success -> {
                val items = result.data.items
                if (items.isEmpty()) {
                    // Never present a successful but empty listing; surface a diagnostic instead.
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
                val cards = CrestHomepage.mapHomepageItems(items, mainUrl)
                if (cards.isEmpty()) {
                    // The listing had parsed cards, but none could be mapped to valid
                    // CloudStream items. Report this distinctly instead of an empty response.
                    val diagnostic = DiagnosticResult(
                        status = AccessStatus.PARSING_ERROR,
                        message = CrestHomepage.MAPPING_EMPTY_MESSAGE,
                        detail = "The homepage listing contained ${items.size} parsed card(s), but " +
                            "none had a valid non-empty title and detail URL for CloudStream.",
                        url = result.diagnostic.url,
                        fromSnapshot = result.diagnostic.fromSnapshot
                    )
                    CrestSettings.setLastStatus(diagnostic)
                    throw ErrorLoadingException(diagnostic.message)
                }
                CrestSettings.setLastStatus(result.diagnostic)
                return newHomePageResponse(
                    name = request.name.ifBlank { CrestHomepage.sectionName(sectionPath) },
                    list = cards.map { it.toSearchResponse() },
                    // hasNext is only advertised when `.pagination` actually links to
                    // `/page/{page + 1}` and the current page produced cards.
                    hasNext = result.data.hasNext && cards.isNotEmpty()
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
                // Every detail page is a single video (even titles containing "Web Series").
                // Related-video cards on the page are recommendations, not episodes.
                newMovieLoadResponse(
                    name = detail.title,
                    url = detail.url,
                    type = TvType.NSFW,
                    dataUrl = detail.url
                ) {
                    posterUrl = detail.posterUrl
                    plot = detail.plot
                    tags = detail.tags
                    year = detail.year
                    duration = detail.durationMinutes
                    recommendations = detail.recommendations.map { it.toSearchResponse() }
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
        var found = false
        val emitted = mutableSetOf<String>()

        suspend fun emit(stream: ParsedVideoSource) {
            if (!emitted.add(stream.url)) return
            // Emit only subtitles that were actually present as <track> data on the page.
            for (subtitle in stream.subtitles) {
                subtitleCallback(newSubtitleFile(subtitle.lang, subtitle.url))
            }
            val path = runCatching { URI(stream.url).path }.getOrNull()
                ?: stream.url.substringBefore('?')
            val lowerPath = path.lowercase()
            val type = when {
                lowerPath.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                lowerPath.endsWith(".mpd") -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            val link = newExtractorLink(
                source = name,
                name = when (type) {
                    ExtractorLinkType.M3U8 -> "$name HLS"
                    ExtractorLinkType.DASH -> "$name DASH"
                    else -> "$name MP4"
                },
                url = stream.url,
                type = type
            ) {
                // Captured CDN requests used https://uncutmaza.cc/ as Referer and sent no cookies.
                referer = "$mainUrl/"
                quality = getQualityFromName(stream.url)
                headers = mapOf(
                    "Referer" to "$mainUrl/",
                    "Origin" to mainUrl,
                    "Accept" to "*/*"
                )
            }
            callback(link)
            found = true
        }

        var streams: List<ParsedVideoSource> = emptyList()
        var embeds: List<String> = emptyList()

        if (CrestParser.isDirectVideoUrl(data)) {
            streams = listOfNotNull(CrestParser.toStreamSource(data, data))
        } else {
            val htmlResult = dataSource.fetchPageHtml(data, referer = null)
            val page = when (htmlResult) {
                is CrestSourceResult.Success -> {
                    CrestSettings.setLastStatus(htmlResult.diagnostic)
                    htmlResult.data
                }
                is CrestSourceResult.Failure -> {
                    CrestSettings.setLastStatus(htmlResult.diagnostic)
                    return false
                }
            }
            val detail = CrestParser.parseDetailHtml(page.html, page.url)
            if (detail != null) {
                streams = detail.sources.filter { it.kind == VideoSourceKind.DIRECT_VIDEO }
                embeds = detail.embeds
            } else {
                streams = CrestParser.parseDirectStreams(page.html, page.url)
                embeds = CrestParser.parseEmbeds(page.html, page.url).map { it.url }
            }
        }

        for (stream in streams) emit(stream)

        for (embed in embeds) {
            // Known embed hosts are resolved by CloudStream's built-in extractors.
            val resolved = try {
                loadExtractor(embed, data, subtitleCallback, callback)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (resolved) {
                found = true
                continue
            }

            // Unknown embed host: fetch the embed page via the data source (snapshot or
            // ordinary network, no browser cookies) and scan it for direct video URLs.
            val embedResult = dataSource.fetchPageHtml(embed, referer = data)
            val embedPage = (embedResult as? CrestSourceResult.Success)?.data ?: continue
            CrestParser.parseDirectStreams(embedPage.html, embed).forEach { emit(it) }
        }

        return found
    }

    private fun ParsedItem.toSearchResponse(): SearchResponse {
        return newMovieSearchResponse(
            name = title,
            url = url,
            type = TvType.NSFW
        ) {
            posterUrl = this@toSearchResponse.posterUrl
            quality = if (this@toSearchResponse.isHd) {
                SearchQuality.HD
            } else {
                this@toSearchResponse.quality?.let { toSearchQuality(it) }
            }
        }
    }

    private fun CrestHomepageCard.toSearchResponse(): SearchResponse {
        return newMovieSearchResponse(
            name = name,
            url = url,
            type = TvType.NSFW
        ) {
            posterUrl = this@toSearchResponse.posterUrl
            quality = if (this@toSearchResponse.isHd) {
                SearchQuality.HD
            } else {
                this@toSearchResponse.quality?.let { toSearchQuality(it) }
            }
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

    companion object {
        const val DEFAULT_MAIN_URL = CrestHomepage.DEFAULT_MAIN_URL
    }
}
