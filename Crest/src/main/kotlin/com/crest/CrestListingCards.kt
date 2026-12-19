package com.crest

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Locale

/**
 * Result of the single shared listing-card detection strategy used by both
 * [CrestParser.parseListing] and [ImportedPagesStore] validation. Keeping one
 * implementation prevents the importer and the parser from disagreeing about what
 * counts as a listing card.
 */
data class ListingDetection(
    val items: List<ParsedItem>,
    val primaryCardCount: Int,
    val candidateAnchors: Int,
    val candidateThumbnailLinks: Int,
    val validCardCount: Int,
    val reason: String,
    val usedStructuralFallback: Boolean = false
)

/**
 * Shared listing-card detection rules.
 *
 * Order of preference:
 * 1. The previously confirmed `a[data-title]` selector. When that selector is present
 *    on the page, its parsing behavior is preserved unchanged.
 * 2. Only when no `a[data-title]` element exists, a conservative structural fallback:
 *    an anchor on the UncutMaza HTTPS site with a detail-like path, a valid non-placeholder
 *    thumbnail image, and a usable title. Navigation, header, footer, sidebar, logo,
 *    advertisement, tracking, search, taxonomy, homepage, media and empty-title links
 *    are excluded, and duplicate detail URLs are removed.
 *
 * The fallback intentionally does not hardcode unverified site-specific class names.
 * The DOM diagnostic probe reports the real page structure so any further selector can
 * be confirmed from device evidence before it is added.
 */
object CrestListingCards {
    const val PRIMARY_CARD_SELECTOR = "a[data-title]"

    private val EXCLUDED_CLASS_PATTERN = Regex(
        "(^|[^a-z])(nav|menu|logo|brand|footer|header|sidebar|widget|advert|sponsor|social|share|breadcrumb|pagination|pager|consent)([^a-z]|$)",
        RegexOption.IGNORE_CASE
    )
    private val EXCLUDED_PATH_PATTERN = Regex(
        "^/(category|tag|author|page|feed|search|wp-|wp-content|wp-json|login|register|account|contact|privacy|dmca|about|terms|disclaimer)(/|$)",
        RegexOption.IGNORE_CASE
    )
    private val MEDIA_EXTENSION_PATTERN = Regex(
        "\\.(jpg|jpeg|png|gif|webp|svg|css|js|zip|rar|pdf)$",
        RegexOption.IGNORE_CASE
    )
    private val PAGINATION_PATH_PATTERN = Regex("/page/\\d+/?$", RegexOption.IGNORE_CASE)
    private val PLACEHOLDER_IMAGE_PATTERN = Regex(
        "(\\.svg([?#].*)?$)|(^data:)|(^about:)|(^\\\\s*$)",
        RegexOption.IGNORE_CASE
    )
    private val CARD_CONTAINER_PATTERN = Regex(
        "(^|[^a-z])(card|video|movie|post|item|entry|media|thumb|grid|box)([^a-z]|$)",
        RegexOption.IGNORE_CASE
    )
    private val HEADING_SELECTOR = "h1, h2, h3, h4, h5, .entry-title, .title, [class*=title]"
    private val GENERIC_ALT_TITLES = setOf(
        "logo", "avatar", "placeholder", "image", "img", "thumbnail", "thumb",
        "no image", "untitled", "banner"
    )
    private val METADATA_ONLY_TITLE = Regex(
        "^(hd|4k|1080p|720p|480p|360p|\\d+(\\.\\d+)?[km]?|\\d{1,2}:\\d{2}(:\\d{2})?|[|•\\-–—\\s])+$",
        RegexOption.IGNORE_CASE
    )
    private val LISTING_HEADING_PATTERN = Regex(
        "(latest|new|recent)\\s+(video|movie|upload|release)s?",
        RegexOption.IGNORE_CASE
    )

    /**
     * True when the document has a recognizable listing heading such as "Latest videos"
     * or "Latest movies". Mirrors the lightweight readiness script's heading check. A
     * heading alone never makes a page importable; structural fallback cards additionally
     * require this heading on the canonical root homepage.
     */
    fun hasListingHeading(document: Document): Boolean {
        val candidates = document.select("h1, h2, h3, h4, h5, h6, [class*=title], [class*=heading]")
        for (index in 0 until minOf(candidates.size, 200)) {
            val text = candidates[index].text().replace(Regex("\\s+"), " ").trim()
            if (LISTING_HEADING_PATTERN.containsMatchIn(text)) return true
        }
        return false
    }

    fun detect(document: Document, baseUrl: String): ListingDetection {
        val primaryElements = document.select(PRIMARY_CARD_SELECTOR)
        val items = if (primaryElements.isNotEmpty()) {
            parsePrimaryCards(primaryElements, baseUrl)
        } else {
            emptyList()
        }

        var candidateAnchors = 0
        var candidateThumbnailLinks = 0
        val fallbackItems = mutableListOf<ParsedItem>()
        val fallbackSeen = LinkedHashSet<String>()

        for (anchor in document.select("a[href]")) {
            if (isExcludedContext(anchor)) continue
            val resolved = CrestParser.normalizeUrl(anchor.attr("href"), baseUrl) ?: continue
            if (!isDetailLikeUrl(resolved)) continue
            candidateAnchors++
            val imageUrl = findValidImage(anchor, baseUrl) ?: continue
            candidateThumbnailLinks++
            val canonical = ImportedPagesStore.canonicalize(resolved) ?: continue
            if (!fallbackSeen.add(canonical)) continue
            val scope = cardScope(anchor)
            val rawTitle = fallbackTitle(anchor, scope) ?: continue
            val normalized = CrestTitleNormalizer.normalize(rawTitle)
            val displayTitle = normalized.displayTitle.takeIf { it.isNotBlank() } ?: continue
            val quality = normalized.quality
            fallbackItems.add(
                ParsedItem(
                    title = displayTitle,
                    url = resolved,
                    posterUrl = imageUrl,
                    duration = scope.selectFirst(".duration")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                    views = scope.selectFirst(".views")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                    rating = CrestParser.extractRating(scope),
                    isHd = scope.selectFirst(".hd-video") != null ||
                        (quality != null && quality.height >= 720),
                    season = normalized.season,
                    episode = normalized.episode,
                    year = normalized.year,
                    quality = quality
                )
            )
        }

        // Primary `a[data-title]` cards win whenever any of them parse. Only when primary
        // parsing yields nothing does the filtered structural fallback supply items, so a
        // stray/broken data-title link cannot hide genuine linked-thumbnail cards.
        val finalItems = if (items.isNotEmpty()) items else fallbackItems
        val usedFallback = items.isEmpty() && fallbackItems.isNotEmpty()
        val reason = when {
            finalItems.isNotEmpty() -> ""
            primaryElements.isNotEmpty() ->
                "Video cards marked with a[data-title] were present, but none had a valid title and link."
            candidateAnchors == 0 ->
                "No detail-like links were found on the page."
            candidateThumbnailLinks == 0 ->
                "$candidateAnchors detail-like link(s) were found, but none contained a valid " +
                    "non-placeholder thumbnail image."
            else ->
                "$candidateThumbnailLinks linked thumbnail candidate(s) were found, but none had a " +
                    "usable title and valid detail URL."
        }
        return ListingDetection(
            items = finalItems,
            primaryCardCount = primaryElements.size,
            candidateAnchors = candidateAnchors,
            candidateThumbnailLinks = candidateThumbnailLinks,
            validCardCount = finalItems.size,
            reason = reason,
            usedStructuralFallback = usedFallback
        )
    }

    private fun parsePrimaryCards(
        primaryElements: List<Element>,
        baseUrl: String
    ): List<ParsedItem> {
        val seenUrls = LinkedHashSet<String>()
        val results = mutableListOf<ParsedItem>()
        for (card in primaryElements) {
            val itemUrl = CrestParser.normalizeUrl(card.attr("href"), baseUrl) ?: continue
            if (!seenUrls.add(itemUrl)) continue

            val rawTitle = CrestParser.extractCardTitle(card) ?: continue
            val normalized = CrestTitleNormalizer.normalize(rawTitle)
            val displayTitle = normalized.displayTitle.takeIf { it.isNotBlank() } ?: continue

            val thumbEl = card.selectFirst("img.video-main-thumb")
            val posterUrl = CrestParser.extractImageUrl(
                thumbEl,
                baseUrl,
                CrestParser.THUMBNAIL_ATTR_PRIORITY
            )
            results.add(
                ParsedItem(
                    title = displayTitle,
                    url = itemUrl,
                    posterUrl = posterUrl,
                    duration = card.selectFirst(".duration")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                    views = card.selectFirst(".views")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                    rating = CrestParser.extractRating(card),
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

    private fun isExcludedContext(element: Element): Boolean {
        var current: Element? = element
        while (current != null) {
            val tag = current.tagName().lowercase(Locale.US)
            if (tag == "body" || tag == "html") break
            if (tag == "nav" || tag == "header" || tag == "footer" || tag == "aside") return true
            val role = current.attr("role").lowercase(Locale.US)
            if (role == "navigation" || role == "banner" || role == "contentinfo") return true
            val cls = current.className().lowercase(Locale.US)
            val id = current.id().lowercase(Locale.US)
            if (EXCLUDED_CLASS_PATTERN.containsMatchIn(cls) ||
                EXCLUDED_CLASS_PATTERN.containsMatchIn(id)
            ) {
                return true
            }
            current = current.parent()
        }
        return false
    }

    /**
     * True when the URL is an HTTPS page on UncutMaza with a detail-like path: not the
     * root homepage, not a search, not a pagination/taxonomy/WordPress/account/media URL.
     */
    fun isDetailLikeUrl(normalizedUrl: String): Boolean {
        val canonical = ImportedPagesStore.canonicalize(normalizedUrl) ?: return false
        if (canonical == ImportedPagesStore.SITE_HOME_URL) return false
        if (ImportedPagesStore.isSearchUrl(canonical)) return false
        val path = try {
            URI(canonical).path.orEmpty()
        } catch (_: Exception) {
            return false
        }
        if (path.isEmpty() || path == "/") return false
        if (EXCLUDED_PATH_PATTERN.containsMatchIn(path)) return false
        if (MEDIA_EXTENSION_PATTERN.containsMatchIn(path)) return false
        if (PAGINATION_PATH_PATTERN.containsMatchIn(path)) return false
        return true
    }

    private fun findValidImage(anchor: Element, baseUrl: String): String? {
        imageUrlIn(anchor, baseUrl)?.let { return it }
        var parent = anchor.parent()
        var hops = 0
        while (parent != null && hops < 3) {
            val tag = parent.tagName().lowercase(Locale.US)
            if (tag == "body" || tag == "html" || tag == "main") break
            val imgs = parent.select("img")
            if (imgs.size in 1..2) {
                imageUrlIn(parent, baseUrl)?.let { return it }
            }
            parent = parent.parent()
            hops++
        }
        return null
    }

    private fun imageUrlIn(scope: Element, baseUrl: String): String? {
        for (img in scope.select("img")) {
            CrestParser.extractImageUrl(img, baseUrl, CrestParser.THUMBNAIL_ATTR_PRIORITY)?.let { url ->
                if (!PLACEHOLDER_IMAGE_PATTERN.containsMatchIn(url)) return url
            }
        }
        return null
    }

    private fun cardScope(anchor: Element): Element {
        var parent = anchor.parent()
        var depth = 0
        while (parent != null && depth < 4) {
            val tag = parent.tagName().lowercase(Locale.US)
            if (tag == "body" || tag == "html" || tag == "main") break
            val cls = (parent.className() + " " + parent.id()).lowercase(Locale.US)
            if (tag == "article" || tag == "li" || CARD_CONTAINER_PATTERN.containsMatchIn(cls)) {
                return parent
            }
            if (tag == "div" &&
                parent.selectFirst("h2, h3, h4, .entry-title, .title") != null &&
                parent.select("a[href]").size <= 3
            ) {
                return parent
            }
            parent = parent.parent()
            depth++
        }
        return anchor
    }

    private fun fallbackTitle(anchor: Element, scope: Element): String? {
        val candidates = mutableListOf<String?>()
        candidates.add(anchor.attr("data-title"))
        candidates.add(anchor.attr("title"))
        candidates.add(anchor.attr("aria-label"))
        candidates.add(scope.selectFirst(HEADING_SELECTOR)?.text())
        candidates.add(anchor.selectFirst("img[alt]")?.attr("alt"))
        candidates.add(scope.selectFirst("img[alt]")?.attr("alt"))
        candidates.add(anchor.text())
        for (raw in candidates) {
            val cleaned = raw.orEmpty().replace(Regex("\\s+"), " ").trim()
            if (cleaned.length !in 2..200) continue
            if (cleaned.lowercase(Locale.US) in GENERIC_ALT_TITLES) continue
            if (METADATA_ONLY_TITLE.matches(cleaned)) continue
            return cleaned
        }
        return null
    }
}
