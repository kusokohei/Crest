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
    val quality: VideoQuality? = null
)

object CrestParser {
    private val THUMBNAIL_ATTR_PRIORITY = listOf("data-lazy-src", "data-src", "src")
    private const val AD_OVERLAY_SELECTOR =
        ".wps-player__happy-inside, .ad-overlay, .advertisement, [data-ad], [class*=advert]"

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
     * Rejects blank strings, `javascript:`, `data:` (including SVG placeholders),
     * and any non-http(s) scheme.
     */
    fun normalizeUrl(rawUrl: String?, baseUrl: String): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("about:", ignoreCase = true)
        ) {
            return null
        }

        return try {
            val normalizedBase = baseUrl.trimEnd('/') + "/"
            val resolved = URI(normalizedBase).resolve(trimmed)
            val scheme = resolved.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") resolved.toString() else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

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

    /**
     * Parses listing/search results from already-obtained HTML without making a new
     * HTTP request (used for user-imported browser snapshots and tests).
     */
    fun parseListingHtml(html: String, pageUrl: String): List<ParsedItem> {
        if (html.isBlank()) return emptyList()
        return parseListing(Jsoup.parse(html, pageUrl), pageUrl)
    }

    /**
     * Parses a detail page from already-obtained HTML without making a new HTTP request.
     */
    fun parseDetailHtml(html: String, pageUrl: String): ParsedDetail? {
        if (html.isBlank()) return null
        return parseDetail(Jsoup.parse(html, pageUrl), pageUrl)
    }

    /**
     * Parses video sources, iframe embeds, and subtitle tracks from already-obtained
     * HTML without making a new HTTP request.
     */
    fun parseVideoSourcesHtml(html: String, pageUrl: String): List<ParsedVideoSource> {
        if (html.isBlank()) return emptyList()
        return parseVideoSources(Jsoup.parse(html, pageUrl), pageUrl)
    }

    /**
     * Parses a listing or search-results page using the verified card selectors:
     * - Card: `a[data-title]`
     * - URL: `href`
     * - Title: `data-title` (fallback: `.entry-header span`)
     * - Thumbnail: `img.video-main-thumb` (`data-lazy-src` -> `data-src` -> `src`)
     * - Metadata: `.duration`, `.views`, `.rating-bar`, `.hd-video`
     *
     * Titles are normalized and duplicate result URLs are removed.
     */
    fun parseListing(document: Document, baseUrl: String): List<ParsedItem> {
        if (looksLikeChallengePage(document)) return emptyList()

        val seenUrls = LinkedHashSet<String>()
        val results = mutableListOf<ParsedItem>()

        for (card in document.select("a[data-title]")) {
            val itemUrl = normalizeUrl(card.attr("href"), baseUrl) ?: continue
            if (!seenUrls.add(itemUrl)) continue

            val rawTitle = extractCardTitle(card) ?: continue
            val normalized = CrestTitleNormalizer.normalize(rawTitle)
            val displayTitle = normalized.displayTitle.takeIf { it.isNotBlank() } ?: continue

            val thumbEl = card.selectFirst("img.video-main-thumb")
            val posterUrl = extractImageUrl(thumbEl, baseUrl, THUMBNAIL_ATTR_PRIORITY)

            results.add(
                ParsedItem(
                    title = displayTitle,
                    url = itemUrl,
                    posterUrl = posterUrl,
                    duration = card.selectFirst(".duration")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                    views = card.selectFirst(".views")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                    rating = extractRating(card),
                    isHd = card.selectFirst(".hd-video") != null,
                    season = normalized.season,
                    episode = normalized.episode,
                    year = normalized.year,
                    quality = normalized.quality
                )
            )
        }

        return results
    }

    /**
     * Parses a video detail page using the verified metadata selectors:
     * - Title: `h1.entry-title`
     * - Poster priority: `meta[property="og:image"]` -> `video[poster]` -> `img.video-main-thumb`
     * - Description: `meta[name="description"]`
     * - Video sources and subtitle tracks: extracted via [parseVideoSources]
     */
    fun parseDetail(document: Document, pageUrl: String): ParsedDetail? {
        if (looksLikeChallengePage(document)) return null

        val rawTitle = document.selectFirst("h1.entry-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val normalized = CrestTitleNormalizer.normalize(rawTitle)
        val displayTitle = normalized.displayTitle.takeIf { it.isNotBlank() } ?: rawTitle

        val posterUrl = extractDetailPoster(document, pageUrl)
        val plot = document.selectFirst("meta[name=\"description\"]")
            ?.attr("content")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return ParsedDetail(
            title = displayTitle,
            url = pageUrl,
            posterUrl = posterUrl,
            plot = plot,
            year = normalized.year,
            sources = parseVideoSources(document, pageUrl),
            season = normalized.season,
            episode = normalized.episode,
            quality = normalized.quality
        )
    }

    /**
     * Detects playable `<video>` / `<source>` elements and `<iframe>` embeds while
     * explicitly ignoring elements inside advertising overlays.
     * Subtitle `<track>` elements are collected only when they carry a valid HTTP(S) URL.
     */
    fun parseVideoSources(document: Document, baseUrl: String): List<ParsedVideoSource> {
        if (looksLikeChallengePage(document)) return emptyList()

        val seenUrls = LinkedHashSet<String>()
        val sources = mutableListOf<ParsedVideoSource>()

        // 1. Direct <video> elements (e.g. `video.js-fluid-player`, `video[src]`, nested sources).
        for (video in document.select("video")) {
            if (isInsideAdOverlay(video)) continue
            val subtitles = parseSubtitleTracks(video, baseUrl)

            val videoSrc = normalizeUrl(video.attr("src"), baseUrl)
            if (videoSrc != null && seenUrls.add(videoSrc)) {
                sources.add(
                    ParsedVideoSource(
                        url = videoSrc,
                        kind = VideoSourceKind.DIRECT_VIDEO,
                        mimeType = video.attr("type").trim().takeIf { it.isNotEmpty() },
                        referer = baseUrl,
                        quality = parseSourceQuality(video, videoSrc),
                        subtitles = subtitles
                    )
                )
            }

            // 2. Nested <source src="..."> elements inside the video tag.
            for (sourceEl in video.select("source[src]")) {
                if (isInsideAdOverlay(sourceEl)) continue
                val sourceUrl = normalizeUrl(sourceEl.attr("src"), baseUrl) ?: continue
                if (seenUrls.add(sourceUrl)) {
                    sources.add(
                        ParsedVideoSource(
                            url = sourceUrl,
                            kind = VideoSourceKind.DIRECT_VIDEO,
                            mimeType = sourceEl.attr("type").trim().takeIf { it.isNotEmpty() },
                            referer = baseUrl,
                            quality = parseSourceQuality(sourceEl, sourceUrl)
                                ?: parseSourceQuality(video, sourceUrl),
                            subtitles = subtitles
                        )
                    )
                }
            }
        }

        // 3. Standalone <video source[src]> fallback in case a video omits class/src on <video>.
        for (sourceEl in document.select("video source[src]")) {
            if (isInsideAdOverlay(sourceEl)) continue
            val sourceUrl = normalizeUrl(sourceEl.attr("src"), baseUrl) ?: continue
            if (seenUrls.add(sourceUrl)) {
                sources.add(
                    ParsedVideoSource(
                        url = sourceUrl,
                        kind = VideoSourceKind.DIRECT_VIDEO,
                        mimeType = sourceEl.attr("type").trim().takeIf { it.isNotEmpty() },
                        referer = baseUrl,
                        quality = parseSourceQuality(sourceEl, sourceUrl)
                    )
                )
            }
        }

        // 4. Embedded <iframe> players outside advertising overlays.
        for (iframe in document.select("iframe[src]")) {
            if (isInsideAdOverlay(iframe)) continue
            val iframeUrl = normalizeUrl(iframe.attr("src"), baseUrl) ?: continue
            if (seenUrls.add(iframeUrl)) {
                sources.add(
                    ParsedVideoSource(
                        url = iframeUrl,
                        kind = VideoSourceKind.IFRAME_EMBED,
                        referer = baseUrl,
                        quality = parseSourceQuality(iframe, iframeUrl)
                    )
                )
            }
        }

        return sources
    }

    private fun extractCardTitle(card: Element): String? {
        val dataTitle = card.attr("data-title").trim()
        if (dataTitle.isNotEmpty()) return dataTitle

        return card.selectFirst(".entry-header span")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun extractRating(card: Element): String? {
        val bar = card.selectFirst(".rating-bar") ?: return null
        val spanText = bar.selectFirst("span")?.text()?.trim()
        if (!spanText.isNullOrEmpty()) return spanText
        return bar.text().trim().takeIf { it.isNotEmpty() }
    }

    private fun extractDetailPoster(document: Document, baseUrl: String): String? {
        // Priority 1: Open Graph image metadata (confirmed valid on inspected detail page).
        val ogImage = document.selectFirst("meta[property=\"og:image\"]")?.attr("content")
        normalizeUrl(ogImage, baseUrl)?.let { return it }

        // Priority 2: Valid poster attribute on a <video> element (when present).
        val videoPoster = document.selectFirst("video[poster]")?.attr("poster")
        normalizeUrl(videoPoster, baseUrl)?.let { return it }

        // Priority 3: Valid thumbnail image (skipping SVG lazy-load placeholders).
        val thumbEl = document.selectFirst("img.video-main-thumb")
        return extractImageUrl(thumbEl, baseUrl, THUMBNAIL_ATTR_PRIORITY)
    }

    private fun extractImageUrl(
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

    private fun isInsideAdOverlay(element: Element): Boolean {
        return element.closest(AD_OVERLAY_SELECTOR) != null
    }
}
