package com.crest

/**
 * A homepage listing entry after Crest's mapping rules have validated it. Kept
 * independent of CloudStream's Android classes so the exact same rules used by
 * [CrestProvider.getMainPage] can be unit-tested deterministically.
 */
data class CrestHomepageCard(
    val name: String,
    val url: String,
    val posterUrl: String?,
    val quality: VideoQuality?
)

/**
 * Pure homepage request/mapping rules shared by the provider and diagnostics.
 */
object CrestHomepage {
    const val DEFAULT_MAIN_URL = "https://uncutmaza.cc"
    const val HOMEPAGE_URL = ImportedPagesStore.SITE_HOME_URL
    const val PAGE_NAME = "Latest Videos"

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
                    quality = item.quality
                )
            )
        }
        return cards
    }
}
