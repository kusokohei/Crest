package com.crest

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Plain data models kept separate from CloudStream's Android/UI classes so
 * parsing rules can be unit-tested deterministically with local HTML fixtures.
 */
data class ParsedItem(
    val title: String,
    val url: String,
    val posterUrl: String? = null,
    val duration: String? = null,
    val views: String? = null,
    val rating: String? = null,
    val isHd: Boolean = false,
    val season: String? = null,
    val episode: String? = null,
    val year: Int? = null,
    val quality: VideoQuality? = null
)

enum class VideoSourceKind {
    DIRECT_VIDEO,
    IFRAME_EMBED
}

data class ParsedSubtitle(
    val url: String,
    val lang: String,
    val label: String? = null
)

data class ParsedVideoSource(
    val url: String,
    val kind: VideoSourceKind,
    val mimeType: String? = null,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val quality: VideoQuality? = null,
    val subtitles: List<ParsedSubtitle> = emptyList()
)

data class ParsedDetail(
    val title: String,
    val url: String,
    val posterUrl: String? = null,
    val plot: String? = null,
    val year: Int? = null,
    val sources: List<ParsedVideoSource> = emptyList(),
    val season: String? = null,
    val episode: String? = null,
    val quality: VideoQuality? = null,
    val tags: List<String> = emptyList(),
    val durationMinutes: Int? = null,
    val recommendations: List<ParsedItem> = emptyList(),
    val embeds: List<String> = emptyList()
)

/**
 * Pure HTML parser for uncutmaza.cc (Retrotube WordPress theme), ported from the
 * captured Uncutmaza selectors while keeping Crest's legacy card/title compatibility.
 *
 * Verified selectors:
 * - listing cards: `.videos-list article.loop-video`
 * - pagination: `.pagination a[href]` containing `/page/<n>`
 * - detail title: `h1.entry-title` (fallback `meta[property=og:title]`)
 * - metadata: og:image, meta[name=description], itemprop=uploadDate/duration
 * - tags: `.tags-list a.label` (fallback `.tags-list a`)
 * - related videos: `.under-video-block article.loop-video`
 * - streams: meta[itemprop=contentUrl], video/source, iframe[srcdoc], inline URLs
 */
object CrestParser {
    const val DEFAULT_BASE_URL = "https://uncutmaza.cc"
    internal val THUMBNAIL_ATTR_PRIORITY = listOf("data-lazy-src", "data-src", "src")
    private const val MAX_TAGS = 15
    internal const val AD_OVERLAY_SELECTOR =
        ".wps-player__happy-inside, .ad-overlay, .advertisement, [data-ad], [class*=advert]"

    private val YEAR_REGEX = Regex("""\b(?:19|20)\d{2}\b""")
    private val ISO_DURATION_REGEX = Regex(
        """P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?""",
        RegexOption.IGNORE_CASE
    )
    private val STREAM_URL_REGEX = Regex(
        """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|webm|mkv|mpd)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val BLOCKED_TITLE_REGEX = Regex(
        """<title[^>]*>\s*(?:just a moment|attention required|page not found|404\b)""",
        RegexOption.IGNORE_CASE
    )
    private val ERROR_404_REGEX = Regex("""class=["'][^"']*\berror404\b""", RegexOption.IGNORE_CASE)

    private val VIDEO_EXTENSIONS = listOf(".m3u8", ".mp4", ".webm", ".mkv", ".mpd")

    // Ad/tracker/placeholder hosts seen or commonly injected around the player.
    private val IGNORED_HOSTS = listOf(
        "cdn.fluidplayer.com",
        "magsrv.com",
        "exoclick.com",
        "juicyads.com",
        "trafficjunky.net",
        "gomatinequisheoi.com",
        "frozenpayerpregnant.com",
        "cloudflare.com",
        "google.com",
        "gstatic.com",
        "doubleclick.net",
        "googlesyndication.com",
        "adskeeper.com",
        "adsterra.com",
        "popads.net",
        "clickadu.com",
        "hilltopads.net"
    )

    /**
     * Builds the confirmed WordPress search URL: `https://uncutmaza.cc/?s={query}`.
     * Returns null when [query] is blank.
     */
    fun buildSearchUrl(query: String, baseUrl: String): String? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        val encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
        return "${baseUrl.trimEnd('/')}/?s=$encoded"
    }

    /**
     * Resolves relative and protocol-relative paths against [baseUrl].
     * Rejects blank strings, `javascript:`, `data:`, `about:` and non-http(s) schemes.
     */
    fun normalizeUrl(rawUrl: String?, baseUrl: String): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("about:", ignoreCase = true) ||
            trimmed == "#"
        ) {
            return null
        }
        val cleaned = trimmed.replace("\\/", "/").replace(" ", "%20")
        return try {
            val resolved = URI(baseUrl.trim()).resolve(cleaned).toString()
            if (resolved.startsWith("http://") || resolved.startsWith("https://")) resolved else null
        } catch (_: Exception) {
            null
        }
    }

    /** Uncutmaza-compatible URL resolution used for streams, cards and embeds. */
    fun resolveUrl(baseUrl: String, raw: String?): String? = normalizeUrl(raw, baseUrl)

    /**
     * Conservative guard so a challenge/error page is never parsed as normal listing HTML.
     * The networking layer classifies challenge responses first; this is defense in depth.
     */
    fun looksLikeChallengePage(document: Document): Boolean {
        val title = document.title().orEmpty().lowercase()
        if (title.contains("just a moment") || title.contains("attention required")) return true
        val html = document.html().lowercase()
        // Strong interstitial markers only. Generic "challenge-platform" or "cf-turnstile"
        // strings can legitimately appear in scripts/widgets on a normal rendered page
        // (for example Cloudflare's JS detections), so they are not treated as proof
        // that the whole document is a challenge page. The HTTP classifier still uses
        // the full marker set plus response headers before any HTML reaches the parser.
        return html.contains("__cf_chl_") ||
            html.contains("cf-browser-verification") ||
            html.contains("enable javascript and cookies to continue")
    }

    /** Uncutmaza blocked/404 guard used by listing, detail and source parsing. */
    fun isBlockedOrNotFound(html: String): Boolean {
        if (BLOCKED_TITLE_REGEX.containsMatchIn(html)) return true
        if (ERROR_404_REGEX.containsMatchIn(html)) return true
        // Short Cloudflare interstitial with no listing markers.
        if (html.length < 2000 && html.contains("cloudflare", ignoreCase = true) &&
            !html.contains("loop-video", ignoreCase = true)
        ) return true
        return false
    }

    private fun isBlockedDocument(document: Document): Boolean {
        return isBlockedOrNotFound(document.outerHtml()) || looksLikeChallengePage(document)
    }

    /**
     * Parses listing/search results from already-obtained HTML without making a new
     * HTTP request (used for user-imported browser snapshots and tests).
     */
    fun parseListingHtml(html: String, pageUrl: String): List<ParsedItem> {
        if (html.isBlank() || isBlockedOrNotFound(html)) return emptyList()
        return parseListing(Jsoup.parse(html, pageUrl), pageUrl)
    }

    /**
     * Parses a detail page from already-obtained HTML without making a new HTTP request.
     */
    fun parseDetailHtml(html: String, pageUrl: String): ParsedDetail? {
        if (html.isBlank() || isBlockedOrNotFound(html)) return null
        return parseDetail(Jsoup.parse(html, pageUrl), pageUrl)
    }

    /**
     * Parses video sources, iframe embeds, and subtitle tracks from already-obtained
     * HTML without making a new HTTP request.
     */
    fun parseVideoSourcesHtml(html: String, pageUrl: String): List<ParsedVideoSource> {
        if (html.isBlank() || isBlockedOrNotFound(html)) return emptyList()
        return parseVideoSources(Jsoup.parse(html, pageUrl), pageUrl)
    }

    /** True when `.pagination a[href]` links to `/page/<currentPage + 1>`. */
    fun hasNextPage(
        html: String,
        currentPage: Int,
        baseUrl: String = DEFAULT_BASE_URL
    ): Boolean {
        val doc = Jsoup.parse(html, baseUrl)
        val next = currentPage + 1
        val nextPageRegex = Regex("""/page/$next/?$""")
        return doc.select(".pagination a[href]").any { anchor ->
            nextPageRegex.containsMatchIn(anchor.attr("href").trim())
        }
    }

    /**
     * Parses a listing or search-results page through the single shared detection
     * strategy in [CrestListingCards]: first the verified Uncutmaza
     * `.videos-list article.loop-video` cards, then legacy `a[data-title]` cards, and
     * only when those yield nothing, the filtered structural fallback.
     */
    fun parseListing(document: Document, baseUrl: String): List<ParsedItem> {
        if (isBlockedDocument(document)) return emptyList()
        return CrestListingCards.detect(document, baseUrl).items
    }

    /**
     * Parses a video detail page using the verified metadata selectors:
     * - Title: `h1.entry-title` -> `meta[property=og:title]`
     * - Poster: `og:image` -> `meta[itemprop=thumbnailUrl]` -> `video[poster]` in srcdoc
     * - Description: `meta[name=description]` -> `og:description` -> `.entry-content p`
     * - Tags: `.tags-list a.label` -> `.tags-list a` (max 15)
     * - Year: uploadDate -> `#video-date` -> title
     * - Duration: ISO 8601 `meta[itemprop=duration]` -> minutes
     * - Recommendations: `.under-video-block article.loop-video` excluding current URL
     */
    fun parseDetail(document: Document, pageUrl: String): ParsedDetail? {
        if (isBlockedDocument(document)) return null

        val rawTitle = document.selectFirst("h1.entry-title")?.text()?.clean()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.clean()
            ?: return null
        if (rawTitle.contains("page not found", ignoreCase = true) ||
            rawTitle.contains("404", ignoreCase = true)
        ) {
            return null
        }
        val normalized = CrestTitleNormalizer.normalize(rawTitle)
        val displayTitle = normalized.displayTitle.takeIf { it.isNotBlank() } ?: rawTitle

        val srcdocHtml = document.select("iframe[srcdoc]")
            .map { it.attr("srcdoc") }
            .filter { it.isNotBlank() }

        val posterRaw = document.selectFirst("meta[property=og:image]")?.attr("content")?.clean()
            ?: document.selectFirst("meta[itemprop=thumbnailUrl]")?.attr("content")?.clean()
            ?: srcdocHtml.asSequence()
                .mapNotNull { Jsoup.parse(it).selectFirst("video[poster]")?.attr("poster")?.clean() }
                .firstOrNull()
            ?: document.selectFirst("video[poster]")?.attr("poster")?.clean()
            ?: extractDetailThumbFallback(document)
        val posterUrl = normalizeUrl(posterRaw, pageUrl)

        val plot = document.selectFirst("meta[name=description]")?.attr("content")?.clean()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.clean()
            ?: document.selectFirst(".entry-content p")?.text()?.clean()

        val tagAnchors = document.select(".tags-list a.label").ifEmpty { document.select(".tags-list a") }
        val tags = tagAnchors
            .mapNotNull { it.text().clean() ?: it.attr("title").clean() }
            .distinct()
            .take(MAX_TAGS)

        val year = YEAR_REGEX.find(document.selectFirst("meta[itemprop=uploadDate]")?.attr("content").orEmpty())
            ?.value?.toIntOrNull()
            ?: YEAR_REGEX.find(document.selectFirst("#video-date")?.text().orEmpty())?.value?.toIntOrNull()
            ?: normalized.year
            ?: YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()

        val durationMinutes = parseIsoDurationMinutes(
            document.selectFirst("meta[itemprop=duration]")?.attr("content")
        )

        val current = normalizePageUrl(pageUrl)
        val recommendations = document.select(".under-video-block article.loop-video")
            .mapNotNull { CrestListingCards.parseUncutmazaCard(it, pageUrl) }
            .filter { normalizePageUrl(it.url) != current }
            .distinctBy { it.url }

        val directSources = collectDirectSources(document, pageUrl)
        val embedSources = collectEmbedSources(document, pageUrl)
        val sources = directSources + embedSources

        return ParsedDetail(
            title = displayTitle,
            url = pageUrl,
            posterUrl = posterUrl,
            plot = plot,
            year = year,
            sources = sources,
            season = normalized.season,
            episode = normalized.episode,
            quality = normalized.quality,
            tags = tags,
            durationMinutes = durationMinutes,
            recommendations = recommendations,
            embeds = embedSources.map { it.url }
        )
    }

    /**
     * Resolves playable `<video>` / `<source>` elements, meta contentUrl, iframe[srcdoc]
     * players, inline stream URLs, and non-player `<iframe>` embeds while ignoring
     * advertising overlays, ignored ad hosts and placeholder `blank.mp4` streams.
     */
    fun parseVideoSources(document: Document, baseUrl: String): List<ParsedVideoSource> {
        if (isBlockedDocument(document)) return emptyList()
        return collectDirectSources(document, baseUrl) + collectEmbedSources(document, baseUrl)
    }

    /**
     * Direct video URLs from meta tags, `<video>/<source>`, iframe[srcdoc] and inline scripts.
     * Mirrors the Uncutmaza scanner: this only looks for media URLs, so a legitimately short
     * page/embed that happens to contain a Cloudflare iframe is not rejected here.
     */
    fun parseDirectStreams(html: String, pageUrl: String = DEFAULT_BASE_URL): List<ParsedVideoSource> {
        if (html.isBlank()) return emptyList()
        return collectDirectSources(Jsoup.parse(html, pageUrl), pageUrl)
    }

    /**
     * Non-player iframe URLs (known/unknown embed hosts), excluding ads and placeholders.
     * Like [parseDirectStreams], this scans an already-fetched page (for example an unknown
     * embed HTML document), so it does not apply the listing/detail blocked-page guard.
     */
    fun parseEmbeds(html: String, pageUrl: String = DEFAULT_BASE_URL): List<ParsedVideoSource> {
        if (html.isBlank()) return emptyList()
        return collectEmbedSources(Jsoup.parse(html, pageUrl), pageUrl)
    }

    fun isDirectVideoUrl(url: String): Boolean {
        val path = runCatching { URI(url).path }.getOrNull() ?: url.substringBefore('?')
        val lower = path.lowercase()
        return VIDEO_EXTENSIONS.any { lower.endsWith(it) }
    }

    /** Converts one raw candidate URL into a validated direct video source, or null. */
    fun toStreamSource(raw: String?, baseUrl: String): ParsedVideoSource? {
        return toVideoSource(raw, baseUrl)
    }

    private fun toVideoSource(
        raw: String?,
        baseUrl: String,
        mimeType: String? = null,
        quality: VideoQuality? = null,
        subtitles: List<ParsedSubtitle> = emptyList()
    ): ParsedVideoSource? {
        val normalized = normalizeCandidate(raw) ?: return null
        val url = normalizeUrl(normalized, baseUrl) ?: return null
        if (!isDirectVideoUrl(url) || isIgnoredStream(url)) return null
        return ParsedVideoSource(
            url = url,
            kind = VideoSourceKind.DIRECT_VIDEO,
            mimeType = mimeType,
            referer = baseUrl,
            quality = quality,
            subtitles = subtitles
        )
    }

    fun parseIsoDurationMinutes(iso: String?): Int? {
        val value = iso?.trim().orEmpty()
        if (value.isEmpty()) return null
        val match = ISO_DURATION_REGEX.matchEntire(value) ?: return null
        val days = match.groupValues[1].toLongOrNull() ?: 0L
        val hours = match.groupValues[2].toLongOrNull() ?: 0L
        val minutes = match.groupValues[3].toLongOrNull() ?: 0L
        val seconds = match.groupValues[4].toLongOrNull() ?: 0L
        val totalMinutes = (days * 24 * 60) + (hours * 60) + minutes + (seconds / 60)
        return totalMinutes.toInt().takeIf { it > 0 }
    }

    private fun collectDirectSources(
        document: Document,
        baseUrl: String
    ): List<ParsedVideoSource> {
        val seen = LinkedHashSet<String>()
        val results = mutableListOf<ParsedVideoSource>()

        fun add(source: ParsedVideoSource?) {
            if (source == null) return
            if (seen.add(source.url)) results.add(source)
        }

        fun addRaw(raw: String?) {
            add(toVideoSource(raw, baseUrl))
        }

        fun addFromSimpleMarkup(markup: String) {
            val inner = Jsoup.parse(markup, baseUrl)
            inner.select("meta[itemprop=contentUrl]").forEach { addRaw(it.attr("content")) }
            inner.select("video[src], video source[src], source[src]").forEach { element ->
                val raw = element.attr("src")
                val mime = element.attr("type").trim().takeIf { it.isNotEmpty() }
                add(toVideoSource(raw, baseUrl, mimeType = mime))
            }
            STREAM_URL_REGEX.findAll(markup).forEach { addRaw(it.value) }
        }

        // 1. Primary source: WordPress/Retrotube itemprop metadata.
        document.select("meta[itemprop=contentUrl]").forEach { addRaw(it.attr("content")) }

        // 2. Plain HTML5 <video> / <source> elements outside advertising overlays.
        for (element in document.select("video[src], video source[src], source[src]")) {
            if (isInsideAdOverlay(element)) continue
            val tag = element.tagName().lowercase()
            val parentVideo = if (tag == "source") nearestVideoAncestor(element) else null
            val subtitles = parseSubtitleTracks(parentVideo ?: element, baseUrl)
            val raw = element.attr("src")
            val mime = element.attr("type").trim().takeIf { it.isNotEmpty() }
            val quality = parseSourceQuality(element, raw)
                ?: parentVideo?.let { parseSourceQuality(it, raw) }
            add(toVideoSource(raw, baseUrl, mimeType = mime, quality = quality, subtitles = subtitles))
        }

        // 3. Captured player: iframe srcdoc holds the FluidPlayer HTML5 <video>.
        document.select("iframe[srcdoc]").forEach { frame ->
            if (isInsideAdOverlay(frame)) return@forEach
            val srcdoc = frame.attr("srcdoc")
            if (srcdoc.isNotBlank()) addFromSimpleMarkup(srcdoc)
        }

        // 4. Final fallback: inline scripts or unparsed markup containing a video URL.
        // Advertising overlays are stripped first so their raw ad URLs cannot leak in.
        val sanitized = document.clone()
        sanitized.select(AD_OVERLAY_SELECTOR).remove()
        addFromSimpleMarkup(sanitized.outerHtml())

        return results
    }

    private fun collectEmbedSources(
        document: Document,
        baseUrl: String
    ): List<ParsedVideoSource> {
        val seen = LinkedHashSet<String>()
        val results = mutableListOf<ParsedVideoSource>()
        val frames = document.select("iframe[src], iframe[data-src]")
        for (frame in frames) {
            if (isInsideAdOverlay(frame)) continue
            val raw = frame.attr("data-src").ifBlank { frame.attr("src") }
            val url = normalizeUrl(raw, baseUrl) ?: continue
            if (isIgnoredEmbed(url)) continue
            if (!seen.add(url)) continue
            results.add(
                ParsedVideoSource(
                    url = url,
                    kind = VideoSourceKind.IFRAME_EMBED,
                    referer = baseUrl
                )
            )
        }
        return results
    }

    internal fun extractCardTitle(card: Element): String? {
        val dataTitle = card.attr("data-title").trim()
        if (dataTitle.isNotEmpty()) return dataTitle

        return card.selectFirst(".entry-header span")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    internal fun extractRating(card: Element): String? {
        val bar = card.selectFirst(".rating-bar") ?: return null
        val spanText = bar.selectFirst("span")?.text()?.trim()
        if (!spanText.isNullOrEmpty()) return spanText
        return bar.text().trim().takeIf { it.isNotEmpty() }
    }

    private fun extractDetailThumbFallback(document: Document): String? {
        val thumbEl = document.selectFirst("img.video-main-thumb")
        return extractImageUrl(thumbEl, document.location(), THUMBNAIL_ATTR_PRIORITY)
            ?: extractImageUrl(thumbEl, DEFAULT_BASE_URL, THUMBNAIL_ATTR_PRIORITY)
    }

    internal fun extractImageUrl(
        element: Element?,
        baseUrl: String,
        attrPriority: List<String>
    ): String? {
        if (element == null) return null
        for (attr in attrPriority) {
            val raw = element.attr(attr).trim()
            if (raw.isEmpty()) continue
            if (raw.startsWith("data:image/svg+xml", ignoreCase = true)) continue
            normalizeUrl(raw, baseUrl)?.let { return it }
        }
        return null
    }

    private fun parseSubtitleTracks(video: Element, baseUrl: String): List<ParsedSubtitle> {
        val subtitles = mutableListOf<ParsedSubtitle>()
        val seen = LinkedHashSet<String>()
        for (track in video.select("track[src]")) {
            if (isInsideAdOverlay(track)) continue
            val kind = track.attr("kind").trim().lowercase()
            if (kind.isNotEmpty() && kind != "subtitles" && kind != "captions") continue
            val url = normalizeUrl(track.attr("src"), baseUrl) ?: continue
            if (!seen.add(url)) continue
            val label = track.attr("label").trim().takeIf { it.isNotEmpty() }
            val lang = track.attr("srclang").trim()
                .ifEmpty { label.orEmpty() }
                .ifEmpty { "und" }
            subtitles.add(ParsedSubtitle(url = url, lang = lang, label = label))
        }
        return subtitles
    }

    private fun parseSourceQuality(element: Element, rawUrl: String): VideoQuality? {
        for (attr in listOf("label", "res", "data-quality", "title")) {
            CrestTitleNormalizer.classifyQuality(element.attr(attr))?.let { return it }
        }
        return CrestTitleNormalizer.classifyQuality(rawUrl)
    }

    private fun nearestVideoAncestor(element: Element): Element? {
        var current: Element? = element.parent()
        var hops = 0
        while (current != null && hops < 6) {
            if (current.tagName().equals("video", ignoreCase = true)) return current
            if (current.tagName().equals("body", ignoreCase = true)) break
            current = current.parent()
            hops++
        }
        return null
    }

    private fun isInsideAdOverlay(element: Element): Boolean {
        return element.closest(AD_OVERLAY_SELECTOR) != null
    }

    private fun normalizeCandidate(raw: String?): String? {
        var value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        value = value.replace("\\/", "/")
        value = value.substringBefore("&quot;").substringBefore("&#").trim()
        repeat(2) { value = value.replace("&amp;", "&") }
        return value.takeIf { it.isNotEmpty() }
    }

    private fun isIgnoredStream(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return true
        val host = uri.host?.lowercase() ?: return true
        if (IGNORED_HOSTS.any { host == it || host.endsWith(".$it") }) return true
        val path = uri.path?.lowercase().orEmpty()
        if (path.endsWith("/blank.mp4") || path.contains("fluidplayer")) return true
        return false
    }

    private fun isIgnoredEmbed(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return true
        val host = uri.host?.lowercase() ?: return true
        if (host == "cloudflare.com" || host.endsWith(".cloudflare.com")) return true
        if (IGNORED_HOSTS.any { host == it || host.endsWith(".$it") }) return true
        val path = uri.path.orEmpty().lowercase()
        if (path.contains("/cdn-cgi/")) return true
        return false
    }

    private fun normalizePageUrl(url: String): String = url.substringBefore('#').trimEnd('/')

    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotBlank() }
}
