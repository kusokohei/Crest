package com.crest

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
    val isHd: Boolean = false
)

enum class VideoSourceKind {
    DIRECT_VIDEO,
    IFRAME_EMBED
}

data class ParsedVideoSource(
    val url: String,
    val kind: VideoSourceKind,
    val mimeType: String? = null
)

data class ParsedDetail(
    val title: String,
    val url: String,
    val posterUrl: String? = null,
    val plot: String? = null,
    val year: Int? = null,
    val sources: List<ParsedVideoSource> = emptyList()
)

object CrestParser {
    private val THUMBNAIL_ATTR_PRIORITY = listOf("data-lazy-src", "data-src", "src")
    private const val AD_OVERLAY_SELECTOR = ".wps-player__happy-inside"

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
     * Parses a listing or search-results page using the verified card selectors:
     * - Card: `a[data-title]`
     * - URL: `href`
     * - Title: `data-title` (fallback: `.entry-header span`)
     * - Thumbnail: `img.video-main-thumb` (`data-lazy-src` -> `data-src` -> `src`)
     * - Metadata: `.duration`, `.views`, `.rating-bar`, `.hd-video`
     */
    fun parseListing(document: Document, baseUrl: String): List<ParsedItem> {
        if (document.body() == null) return emptyList()

        val seenUrls = LinkedHashSet<String>()
        val results = mutableListOf<ParsedItem>()

        for (card in document.select("a[data-title]")) {
            val itemUrl = normalizeUrl(card.attr("href"), baseUrl) ?: continue
            if (!seenUrls.add(itemUrl)) continue

            val title = extractCardTitle(card) ?: continue
            val thumbEl = card.selectFirst("img.video-main-thumb")
            val posterUrl = extractImageUrl(thumbEl, baseUrl, THUMBNAIL_ATTR_PRIORITY)

            results.add(
                ParsedItem(
                    title = title,
                    url = itemUrl,
                    posterUrl = posterUrl,
                    duration = card.selectFirst(".duration")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                    views = card.selectFirst(".views")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                    rating = extractRating(card),
                    isHd = card.selectFirst(".hd-video") != null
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
     * - Video sources: extracted via [parseVideoSources]
     */
    fun parseDetail(document: Document, pageUrl: String): ParsedDetail? {
        if (document.body() == null) return null

        val title = document.selectFirst("h1.entry-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null

        val posterUrl = extractDetailPoster(document, pageUrl)
        val plot = document.selectFirst("meta[name=\"description\"]")
            ?.attr("content")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return ParsedDetail(
            title = title,
            url = pageUrl,
            posterUrl = posterUrl,
            plot = plot,
            sources = parseVideoSources(document, pageUrl)
        )
    }

    /**
     * Detects playable `<video>` / `<source>` elements and `<iframe>` embeds while
     * explicitly ignoring elements inside the documented `.wps-player__happy-inside`
     * advertising overlay.
     */
    fun parseVideoSources(document: Document, baseUrl: String): List<ParsedVideoSource> {
        if (document.body() == null) return emptyList()

        val seenUrls = LinkedHashSet<String>()
        val sources = mutableListOf<ParsedVideoSource>()

        // 1. Direct <video> elements (e.g. `video.js-fluid-player`, `video[src]`).
        for (video in document.select("video.js-fluid-player, video[src]")) {
            if (isInsideAdOverlay(video)) continue

            val videoSrc = normalizeUrl(video.attr("src"), baseUrl)
            if (videoSrc != null && seenUrls.add(videoSrc)) {
                sources.add(
                    ParsedVideoSource(
                        url = videoSrc,
                        kind = VideoSourceKind.DIRECT_VIDEO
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
                            mimeType = sourceEl.attr("type").trim().takeIf { it.isNotEmpty() }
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
                        mimeType = sourceEl.attr("type").trim().takeIf { it.isNotEmpty() }
                    )
                )
            }
        }

        // 4. Embedded <iframe> players outside the ad overlay.
        for (iframe in document.select("iframe[src]")) {
            if (isInsideAdOverlay(iframe)) continue
            val iframeUrl = normalizeUrl(iframe.attr("src"), baseUrl) ?: continue
            if (seenUrls.add(iframeUrl)) {
                sources.add(
                    ParsedVideoSource(
                        url = iframeUrl,
                        kind = VideoSourceKind.IFRAME_EMBED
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

    private fun isInsideAdOverlay(element: Element): Boolean {
        return element.closest(AD_OVERLAY_SELECTOR) != null
    }
}
