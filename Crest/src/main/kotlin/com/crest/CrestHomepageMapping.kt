package com.crest

import java.net.URI
import java.util.Locale

/**
 * A homepage listing entry after Crest's mapping rules have validated it. Kept
 * independent of CloudStream's Android classes so the exact same rules used by
 * [CrestProvider.getMainPage] can be unit-tested deterministically.
 */
data class CrestHomepageCard(
    val name: String,
    val url: String,
    val posterUrl: String?,
    val quality: VideoQuality?,
    val isHd: Boolean = false
)

/**
 * One of the seven UncutMaza homepage sections declared in [CrestProvider.mainPage].
 * [path] is the canonical site path (root is "/") and [name] matches the Uncutmaza
 * extension's section labels.
 */
data class HomepageSection(
    val path: String,
    val name: String
)

/**
 * Pure homepage request/mapping rules shared by the provider and diagnostics.
 */
object CrestHomepage {
    const val DEFAULT_MAIN_URL = "https://uncutmaza.cc"
    const val HOMEPAGE_URL = ImportedPagesStore.SITE_HOME_URL
    const val PAGE_NAME = "Latest Videos"

    /** The seven homepage sections verified from the Uncutmaza extension, in order. */
    val SECTIONS: List<HomepageSection> = listOf(
        HomepageSection("/", PAGE_NAME),
        HomepageSection("/tag/2026-hindi-sex-video", "2026 Hindi Sex Video"),
        HomepageSection("/category/hindi-hot-web-series", "Hindi Hot Web Series"),
        HomepageSection("/category/porn-web-series", "Porn Web Series"),
        HomepageSection("/category/hindi-uncut-films", "Hindi Uncut Films"),
        HomepageSection("/category/ullu-originals-web-series", "Ullu Originals Web Series"),
        HomepageSection("/category/niks-indian-porn", "Niks Indian Porn")
    )

    /** Shown whenever Latest Videos has no imported homepage listing to populate it. */
    const val HOMEPAGE_MISSING_MESSAGE =
        "Homepage not imported. Open Website Browser, navigate to https://uncutmaza.cc/, " +
            "wait for the video listing to appear, then select Import Current Page."

    /** The imported homepage snapshot exists but its HTML has no recognized cards. */
    const val IMPORTED_HOMEPAGE_NO_CARDS_MESSAGE =
        "Parsing failed: the imported homepage snapshot contains no video listing cards (a[data-title] or linked thumbnail cards)."

    /** Live HTML was fetched successfully, but parser extraction found no cards. */
    const val PARSER_FAILED_MESSAGE =
        "Parser failed: no video listing cards (a[data-title] or linked thumbnail cards) were found in the fetched homepage HTML."

    /** The homepage had cards, but CloudStream item conversion produced nothing. */
    const val MAPPING_EMPTY_MESSAGE =
        "Homepage mapping failed: the homepage listing produced no CloudStream items. " +
            "Open Website Browser, navigate to https://uncutmaza.cc/, wait for the video listing " +
            "to appear, then select Import Current Page."

    fun homepageUrl(baseUrl: String = DEFAULT_MAIN_URL): String = "${baseUrl.trimEnd('/')}/"

    fun sectionUrl(path: String, baseUrl: String = DEFAULT_MAIN_URL): String {
        val base = baseUrl.trimEnd('/')
        return if (path == "/") "$base/" else "$base$path"
    }

    /** Page 1 is the section URL itself; page 2+ appends `/page/{page}`. */
    fun pagedSectionUrl(path: String, page: Int, baseUrl: String = DEFAULT_MAIN_URL): String {
        if (page <= 1) return sectionUrl(path, baseUrl)
        return "${sectionUrl(path, baseUrl).trimEnd('/')}/page/$page"
    }

    fun sectionName(path: String): String =
        SECTIONS.firstOrNull { it.path == path }?.name ?: PAGE_NAME

    /**
     * Returns the registered section path when [requestData] is one of the seven
     * UncutMaza section URLs for [baseUrl] (root "/" or a registered tag/category),
     * ignoring a trailing slash. Rejects search queries, `/page/N` URLs, detail pages,
     * non-HTTP schemes, user-info, and foreign hosts. A blank/null request maps to the
     * root homepage section, matching the previous root-only behavior.
     */
    fun sectionPathForUrl(
        requestData: String?,
        baseUrl: String = DEFAULT_MAIN_URL
    ): String? {
        val raw = requestData?.trim().orEmpty()
        if (raw.isEmpty()) return "/"
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return null
        val target = try {
            URI(raw)
        } catch (_: Exception) {
            return null
        }
        val base = try {
            URI(baseUrl.trim())
        } catch (_: Exception) {
            return null
        }
        val scheme = target.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!scheme.equals(base.scheme, ignoreCase = true)) return null
        if (target.rawUserInfo != null) return null
        val targetHost = target.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return null
        val baseHost = base.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return null
        if (targetHost != baseHost) return null
        if (!target.rawQuery.isNullOrEmpty() || !target.rawFragment.isNullOrEmpty()) return null
        if (effectivePort(target) != effectivePort(base)) return null

        val rawPath = target.rawPath.orEmpty()
        if (rawPath.contains('%')) return null
        val segments = rawPath.split('/')
        if (segments.any { it == "." || it == ".." }) return null
        if (rawPath.contains("//")) return null
        val path = if (rawPath.isEmpty() || rawPath == "/") "/" else rawPath.trimEnd('/')
        return SECTIONS.firstOrNull { it.path == path }?.path
    }

    /**
     * Returns the registered section path when [url] is a listing URL for [baseUrl]:
     * the root, one of the registered tag/category sections, or a `/page/{n}` (n >= 2)
     * page of the root or a registered section. Rejects search queries, fragments,
     * detail pages, unregistered paths, `/page/1`, foreign hosts, and non-HTTP schemes.
     * Used by WebView auto-import and capture validation to accept listing pages only.
     */
    fun listingSectionPath(
        url: String?,
        baseUrl: String = DEFAULT_MAIN_URL
    ): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty() || raw.any { it.isWhitespace() || it.isISOControl() }) return null
        sectionPathForUrl(raw, baseUrl)?.let { return it }
        val target = try {
            URI(raw)
        } catch (_: Exception) {
            return null
        }
        val base = try {
            URI(baseUrl.trim())
        } catch (_: Exception) {
            return null
        }
        val scheme = target.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!scheme.equals(base.scheme, ignoreCase = true)) return null
        if (target.rawUserInfo != null) return null
        val targetHost = target.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return null
        val baseHost = base.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return null
        if (targetHost != baseHost) return null
        if (!target.rawQuery.isNullOrEmpty() || !target.rawFragment.isNullOrEmpty()) return null
        if (effectivePort(target) != effectivePort(base)) return null

        val rawPath = target.rawPath.orEmpty()
        if (rawPath.contains('%') || rawPath.contains("//")) return null
        val segments = rawPath.split('/')
        if (segments.any { it == "." || it == ".." }) return null
        val trimmed = rawPath.trimEnd('/')
        val marker = "/page/"
        val markerIndex = trimmed.lastIndexOf(marker)
        if (markerIndex < 0) return null
        val page = trimmed.substring(markerIndex + marker.length).toIntOrNull() ?: return null
        if (page < 2) return null
        val prefix = trimmed.substring(0, markerIndex)
        val sectionPath = if (prefix.isEmpty()) "/" else prefix
        return SECTIONS.firstOrNull { it.path == sectionPath }?.path
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port != -1) return uri.port
        return if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80
    }

    /**
     * True when [requestData] refers to the canonical homepage root, accepting both
     * `https://uncutmaza.cc` and `https://uncutmaza.cc/` as equivalent. Detail pages,
     * search URLs, and paginated URLs never match a homepage request.
     */
    fun isHomepageRequestUrl(
        requestData: String?,
        baseUrl: String = DEFAULT_MAIN_URL
    ): Boolean {
        val raw = requestData?.trim().orEmpty()
        if (raw.isEmpty()) return true
        val expected = ImportedPagesStore.canonicalize(homepageUrl(baseUrl))
        val actual = ImportedPagesStore.canonicalize(raw)
        if (expected != null && actual != null) return actual == expected
        return raw.trimEnd('/') == baseUrl.trimEnd('/')
    }

    /**
     * Converts parsed homepage listing items into validated CloudStream-bound cards.
     * Items without a non-empty title, without an HTTP(S) URL, or whose URL points
     * back at the homepage or a search page are dropped rather than shown as cards.
     * Order and deduplication follow [CrestParser.parseListing].
     */
    fun mapHomepageItems(
        items: List<ParsedItem>,
        baseUrl: String = DEFAULT_MAIN_URL
    ): List<CrestHomepageCard> {
        val seen = LinkedHashSet<String>()
        val cards = mutableListOf<CrestHomepageCard>()
        for (item in items) {
            val name = item.title.trim()
            if (name.isEmpty()) continue
            val url = CrestParser.normalizeUrl(item.url, baseUrl) ?: continue
            val canonical = ImportedPagesStore.canonicalize(url) ?: continue
            if (canonical == ImportedPagesStore.SITE_HOME_URL) continue
            if (ImportedPagesStore.isSearchUrl(canonical)) continue
            if (!seen.add(canonical)) continue
            cards.add(
                CrestHomepageCard(
                    name = name,
                    url = canonical,
                    posterUrl = item.posterUrl,
                    quality = item.quality,
                    isHd = item.isHd
                )
            )
        }
        return cards
    }
}
