package com.crest

/**
 * Active source mode selected from [AuthorizedCredentials].
 */
enum class DataSourceMode(val displayName: String) {
    ORIGINAL_HTML("Original HTML Source"),
    AUTHORIZED_API_UNCONFIGURED("Authorized API Source (schema not yet configured)")
}

/**
 * Outcome wrapper for data-source operations so callers can surface
 * accurate access diagnostics instead of silently swallowing failures.
 */
sealed class CrestSourceResult<out T> {
    data class Success<T>(val data: T, val diagnostic: DiagnosticResult) : CrestSourceResult<T>()
    data class Failure(val diagnostic: DiagnosticResult) : CrestSourceResult<Nothing>()
}

/**
 * Abstraction keeping homepage, search, detail metadata, and video source retrieval
 * independent so an authorized JSON API implementation can be added later without
 * changing [CrestParser] or inventing unverified endpoints.
 */
interface CrestDataSource {
    val mode: DataSourceMode
    suspend fun fetchHomepage(page: Int): CrestSourceResult<List<ParsedItem>>
    suspend fun search(query: String): CrestSourceResult<List<ParsedItem>>
    suspend fun fetchDetail(url: String): CrestSourceResult<ParsedDetail>
    suspend fun fetchVideoSources(url: String): CrestSourceResult<List<ParsedVideoSource>>
}

/**
 * Selects the active [CrestDataSource] based on the saved settings.
 * When an authorized API base URL is saved, Crest does NOT silently fall back
 * to the original HTML site (which would show a misleading Cloudflare 403).
 */
object CrestDataSourceSelector {
    fun resolveMode(credentials: AuthorizedCredentials): DataSourceMode {
        return if (credentials.apiBaseUrl.isNullOrBlank()) {
            DataSourceMode.ORIGINAL_HTML
        } else {
            DataSourceMode.AUTHORIZED_API_UNCONFIGURED
        }
    }

    fun select(
        network: CrestNetwork,
        htmlBaseUrl: String,
        credentials: AuthorizedCredentials,
        importedSnapshotProvider: ((String) -> ImportedPageSnapshot?)? = null,
        homepageLookupProvider: (() -> HomepageSnapshotLookup)? = null
    ): CrestDataSource {
        return when (resolveMode(credentials)) {
            DataSourceMode.ORIGINAL_HTML -> HtmlCrestDataSource(
                network = network,
                baseUrl = htmlBaseUrl,
                importedSnapshotProvider = importedSnapshotProvider,
                homepageLookupProvider = homepageLookupProvider
            )
            DataSourceMode.AUTHORIZED_API_UNCONFIGURED -> UnconfiguredApiCrestDataSource(
                apiBaseUrl = credentials.apiBaseUrl.orEmpty()
            )
        }
    }
}

/**
 * Returned when the user has configured an Authorized API Base URL, but no
 * documented JSON API endpoint paths / response schema have been implemented yet.
 */
class UnconfiguredApiCrestDataSource(
    private val apiBaseUrl: String
) : CrestDataSource {
    override val mode: DataSourceMode = DataSourceMode.AUTHORIZED_API_UNCONFIGURED

    private fun unconfiguredFailure(): CrestSourceResult.Failure {
        val safeUrl = CrestAccessDiagnostics.redactSecrets(apiBaseUrl)
        return CrestSourceResult.Failure(
            DiagnosticResult(
                status = AccessStatus.UNEXPECTED_JSON,
                message = "Authorized API URL is saved, but API endpoint mappings are not implemented yet.",
                detail = "Crest did not fall back to the original HTML site. Provide documented API paths and sample JSON to enable API mode.",
                url = safeUrl
            )
        )
    }

    override suspend fun fetchHomepage(page: Int): CrestSourceResult<List<ParsedItem>> = unconfiguredFailure()
    override suspend fun search(query: String): CrestSourceResult<List<ParsedItem>> = unconfiguredFailure()
    override suspend fun fetchDetail(url: String): CrestSourceResult<ParsedDetail> = unconfiguredFailure()
    override suspend fun fetchVideoSources(url: String): CrestSourceResult<List<ParsedVideoSource>> = unconfiguredFailure()
}

/**
 * Default HTML-backed data source using [CrestNetwork] and the verified
 * selectors in [CrestParser].
 *
 * If the user has imported a page snapshot for the exact canonical URL being requested
 * (via the visible browser's "Import Current Page" button), that snapshot is parsed
 * directly and no HTTP request is made. Pages without a matching snapshot keep the
 * normal HTTP behavior; an unrelated snapshot is never substituted.
 */
class HtmlCrestDataSource(
    private val network: CrestNetwork,
    private val baseUrl: String,
    private val importedSnapshotProvider: ((String) -> ImportedPageSnapshot?)? = null,
    private val homepageLookupProvider: (() -> HomepageSnapshotLookup)? = null
) : CrestDataSource {
    override val mode: DataSourceMode = DataSourceMode.ORIGINAL_HTML

    private val snapshotFinder: (String) -> ImportedPageSnapshot? =
        importedSnapshotProvider ?: { url -> CrestImportedPages.find(url) }

    /**
     * When the caller supplies only the generic snapshot provider (tests/legacy), derive a
     * homepage lookup from it that still rejects non-root and non-LISTING snapshots. With
     * the default provider, the store's explicit [CrestImportedPages.lookupHomepage] is
     * used so expired homepages are reported as expired rather than missing.
     */
    private val homepageLookup: () -> HomepageSnapshotLookup =
        homepageLookupProvider ?: if (importedSnapshotProvider == null) {
            { CrestImportedPages.lookupHomepage() }
        } else {
            { deriveHomepageLookup() }
        }

    override suspend fun fetchHomepage(page: Int): CrestSourceResult<List<ParsedItem>> {
        val base = baseUrl.trimEnd('/')
        if (page <= 1) {
            return when (val lookup = homepageLookup()) {
                is HomepageSnapshotLookup.Found -> homepageFromSnapshot(lookup.snapshot)
                is HomepageSnapshotLookup.Expired -> CrestSourceResult.Failure(
                    DiagnosticResult(
                        status = AccessStatus.SNAPSHOT_EXPIRED,
                        message = "The imported homepage snapshot expired. Open Website Browser, navigate to " +
                            "${ImportedPagesStore.SITE_HOME_URL}, wait for the video listing to appear, then select Import Current Page.",
                        detail = "The expired snapshot imported at " +
                            "${ImportedPagesStore.formatTimestamp(lookup.importedAtMillis)} was not used. " +
                            "No live HTTP request was made.",
                        url = CrestAccessDiagnostics.redactSecrets(ImportedPagesStore.SITE_HOME_URL)
                    )
                )
                is HomepageSnapshotLookup.WrongPageType -> {
                    val type = lookup.pageType?.displayName ?: "non-listing page"
                    CrestSourceResult.Failure(
                        DiagnosticResult(
                            status = AccessStatus.PARSING_ERROR,
                            message = "The imported snapshot for the homepage URL is a $type, not the homepage listing. " +
                                CrestHomepage.HOMEPAGE_MISSING_MESSAGE,
                            detail = "Detail and search page snapshots are never substituted for the homepage listing.",
                            url = CrestAccessDiagnostics.redactSecrets(ImportedPagesStore.SITE_HOME_URL)
                        )
                    )
                }
                is HomepageSnapshotLookup.NoCards -> CrestSourceResult.Failure(
                    DiagnosticResult(
                        status = AccessStatus.PARSING_ERROR,
                        message = CrestHomepage.IMPORTED_HOMEPAGE_NO_CARDS_MESSAGE,
                        detail = "Parsing failed: the imported homepage snapshot contains no recognized video " +
                            "listing cards (a[data-title] or linked thumbnail cards). Open Website Browser, navigate to " +
                            "${ImportedPagesStore.SITE_HOME_URL}, wait for the video listing to appear, then select Import Current Page.",
                        url = CrestAccessDiagnostics.redactSecrets(lookup.url)
                    )
                )
                HomepageSnapshotLookup.Missing -> fetchHomepageLive("$base/", homepageMissing = true)
            }
        }

        // Page 2+ is only served from an exact snapshot for that page URL or live HTTP;
        // the root homepage snapshot is never reused for other page numbers.
        val pageUrl = "$base/page/$page"
        findSnapshot(pageUrl)?.let { snapshot ->
            val items = CrestParser.parseListingHtml(snapshot.html, snapshot.url)
            if (items.isEmpty()) {
                return CrestSourceResult.Failure(
                    DiagnosticResult(
                        status = AccessStatus.PARSING_ERROR,
                        message = "Parsing failed: the imported page snapshot contains no video listing cards (a[data-title] or linked thumbnail cards).",
                        detail = "Re-import the page in Crest Settings → Website Browser after it has finished rendering.",
                        url = CrestAccessDiagnostics.redactSecrets(snapshot.url)
                    )
                )
            }
            return CrestSourceResult.Success(items, snapshotDiagnostic(snapshot))
        }
        return fetchHomepageLive(pageUrl, homepageMissing = false)
    }

    private fun homepageFromSnapshot(snapshot: ImportedPageSnapshot): CrestSourceResult<List<ParsedItem>> {
        val items = CrestParser.parseListingHtml(snapshot.html, snapshot.url)
        if (items.isEmpty()) {
            return CrestSourceResult.Failure(
                DiagnosticResult(
                    status = AccessStatus.PARSING_ERROR,
                    message = CrestHomepage.IMPORTED_HOMEPAGE_NO_CARDS_MESSAGE,
                    detail = "Parsing failed: the imported homepage snapshot contains no recognized video " +
                        "listing cards (a[data-title] or linked thumbnail cards). Open Website Browser, navigate to " +
                        "${ImportedPagesStore.SITE_HOME_URL}, wait for the video listing to appear, then select Import Current Page.",
                    url = CrestAccessDiagnostics.redactSecrets(snapshot.url)
                )
            )
        }
        return CrestSourceResult.Success(items, snapshotDiagnostic(snapshot))
    }

    private fun deriveHomepageLookup(): HomepageSnapshotLookup {
        val root = ImportedPagesStore.SITE_HOME_URL
        val snapshot = snapshotFinder(root) ?: return HomepageSnapshotLookup.Missing
        if (ImportedPagesStore.canonicalize(snapshot.url) != root) {
            return HomepageSnapshotLookup.WrongPageType(snapshot.pageType)
        }
        if (snapshot.pageType == ImportedPageType.DETAIL || snapshot.pageType == ImportedPageType.SEARCH) {
            return HomepageSnapshotLookup.WrongPageType(snapshot.pageType)
        }
        val cards = CrestParser.parseListingHtml(snapshot.html, root)
        if (cards.isEmpty()) {
            val document = org.jsoup.Jsoup.parse(snapshot.html, root)
            if (CrestParser.looksLikeChallengePage(document)) return HomepageSnapshotLookup.Missing
            return HomepageSnapshotLookup.NoCards(root)
        }
        return HomepageSnapshotLookup.Found(
            snapshot.copy(
                url = root,
                pageType = ImportedPageType.LISTING,
                cardCount = cards.size
            )
        )
    }

    private suspend fun fetchHomepageLive(
        pageUrl: String,
        homepageMissing: Boolean
    ): CrestSourceResult<List<ParsedItem>> {
        return when (val result = network.fetchHtml(pageUrl)) {
            is CrestFetchResult.Success -> {
                val items = CrestParser.parseListing(result.asDocument(baseUrl), baseUrl)
                if (items.isEmpty()) {
                    val detail = buildString {
                        append("Parser failed: the fetched HTML did not contain the expected listing cards ")
                        append("(a[data-title] or linked thumbnail cards). This is a parsing failure, not a Cloudflare challenge.")
                        if (homepageMissing) {
                            append(' ')
                            append(CrestHomepage.HOMEPAGE_MISSING_MESSAGE)
                        }
                    }
                    CrestSourceResult.Failure(
                        DiagnosticResult(
                            status = AccessStatus.PARSING_ERROR,
                            httpCode = result.response.statusCode,
                            message = CrestHomepage.PARSER_FAILED_MESSAGE,
                            detail = detail,
                            url = CrestAccessDiagnostics.redactSecrets(pageUrl)
                        )
                    )
                } else {
                    CrestSourceResult.Success(items, result.diagnostic)
                }
            }

            is CrestFetchResult.Failure -> {
                val diagnostic = result.diagnostic
                if (!homepageMissing) {
                    CrestSourceResult.Failure(withImportHint(diagnostic, pageUrl))
                } else {
                    // Keep the real live HTTP classification (for example CHALLENGE_PAGE for
                    // HTTP 403 Cloudflare) but lead with the explicit missing-homepage instruction.
                    val liveOutcome = "Live HTTP request result: ${diagnostic.message}"
                    val detail = listOfNotNull(
                        diagnostic.detail,
                        liveOutcome,
                        "No imported homepage snapshot is stored for ${ImportedPagesStore.SITE_HOME_URL}."
                    ).joinToString(" ")
                    CrestSourceResult.Failure(
                        diagnostic.copy(
                            message = CrestHomepage.HOMEPAGE_MISSING_MESSAGE,
                            detail = detail,
                            url = diagnostic.url ?: CrestAccessDiagnostics.redactSecrets(pageUrl)
                        )
                    )
                }
            }
        }
    }

    override suspend fun search(query: String): CrestSourceResult<List<ParsedItem>> {
        val searchUrl = CrestParser.buildSearchUrl(query, baseUrl)
            ?: return CrestSourceResult.Failure(
                DiagnosticResult(
                    status = AccessStatus.INVALID_URL,
                    message = "Search query is empty."
                )
            )

        findSnapshot(searchUrl)?.let { snapshot ->
            val items = CrestParser.parseListingHtml(snapshot.html, snapshot.url)
            if (items.isEmpty()) {
                return CrestSourceResult.Failure(
                    DiagnosticResult(
                        status = AccessStatus.PARSING_ERROR,
                        message = "Parsing failed: the imported search results snapshot contains no video listing cards (a[data-title] or linked thumbnail cards).",
                        detail = "Re-import the search results page in Crest Settings → Website Browser after it has finished rendering.",
                        url = CrestAccessDiagnostics.redactSecrets(snapshot.url)
                    )
                )
            }
            return CrestSourceResult.Success(items, snapshotDiagnostic(snapshot, isSearchQuery = query))
        }
        return when (val result = network.fetchHtml(searchUrl, referer = "${baseUrl.trimEnd('/')}/")) {
            is CrestFetchResult.Success -> {
                val items = CrestParser.parseListing(result.asDocument(baseUrl), baseUrl)
                CrestSourceResult.Success(items, result.diagnostic)
            }

            is CrestFetchResult.Failure -> CrestSourceResult.Failure(
                withImportHint(result.diagnostic, searchUrl)
            )
        }
    }

    override suspend fun fetchDetail(url: String): CrestSourceResult<ParsedDetail> {
        val absoluteUrl = CrestParser.normalizeUrl(url, baseUrl)
            ?: return CrestSourceResult.Failure(
                DiagnosticResult(
                    status = AccessStatus.INVALID_URL,
                    message = "Invalid detail URL.",
                    url = CrestAccessDiagnostics.redactSecrets(url)
                )
            )

        findSnapshot(absoluteUrl)?.let { snapshot ->
            val detail = CrestParser.parseDetailHtml(snapshot.html, snapshot.url)
                ?: return CrestSourceResult.Failure(
                    DiagnosticResult(
                        status = AccessStatus.PARSING_ERROR,
                        message = "Parsing failed: the imported snapshot did not contain expected detail metadata (h1.entry-title).",
                        detail = "Re-import this page in Crest Settings → Website Browser after it has finished loading.",
                        url = CrestAccessDiagnostics.redactSecrets(snapshot.url)
                    )
                )
            return CrestSourceResult.Success(detail, snapshotDiagnostic(snapshot))
        }

        return when (val result = network.fetchHtml(absoluteUrl, referer = "${baseUrl.trimEnd('/')}/")) {
            is CrestFetchResult.Success -> {
                val detail = CrestParser.parseDetail(result.asDocument(absoluteUrl), absoluteUrl)
                    ?: return CrestSourceResult.Failure(
                        DiagnosticResult(
                            status = AccessStatus.PARSING_ERROR,
                            httpCode = result.response.statusCode,
                            message = "Parsing failed: HTML was fetched successfully, but expected detail metadata (h1.entry-title) was not found.",
                            detail = "This is a parsing failure, not a network failure. The page layout may have changed or may be a challenge page.",
                            url = CrestAccessDiagnostics.redactSecrets(absoluteUrl)
                        )
                    )
                CrestSourceResult.Success(detail, result.diagnostic)
            }

            is CrestFetchResult.Failure -> CrestSourceResult.Failure(
                withImportHint(result.diagnostic, absoluteUrl)
            )
        }
    }

    override suspend fun fetchVideoSources(url: String): CrestSourceResult<List<ParsedVideoSource>> {
        val absoluteUrl = CrestParser.normalizeUrl(url, baseUrl)
            ?: return CrestSourceResult.Failure(
                DiagnosticResult(
                    status = AccessStatus.INVALID_URL,
                    message = "Invalid video page URL.",
                    url = CrestAccessDiagnostics.redactSecrets(url)
                )
            )

        findSnapshot(absoluteUrl)?.let { snapshot ->
            val sources = CrestParser.parseVideoSourcesHtml(snapshot.html, snapshot.url)
            return CrestSourceResult.Success(sources, snapshotDiagnostic(snapshot))
        }

        return when (val result = network.fetchHtml(absoluteUrl, referer = "${baseUrl.trimEnd('/')}/")) {
            is CrestFetchResult.Success -> {
                val sources = CrestParser.parseVideoSources(result.asDocument(absoluteUrl), absoluteUrl)
                CrestSourceResult.Success(sources, result.diagnostic)
            }

            is CrestFetchResult.Failure -> CrestSourceResult.Failure(
                withImportHint(result.diagnostic, absoluteUrl)
            )
        }
    }

    /**
     * Looks up a snapshot only when its canonical URL matches the requested page URL.
     */
    private fun findSnapshot(requestedUrl: String): ImportedPageSnapshot? {
        val canonical = ImportedPagesStore.canonicalize(requestedUrl) ?: return null
        val snapshot = snapshotFinder(canonical) ?: return null
        if (snapshot.url != canonical) return null
        return snapshot
    }

    private fun snapshotDiagnostic(
        snapshot: ImportedPageSnapshot,
        isSearchQuery: String? = null
    ): DiagnosticResult {
        val safeUrl = CrestAccessDiagnostics.redactSecrets(snapshot.url)
        val type = snapshot.pageType?.displayName ?: "Unidentified page"
        val importedAt = ImportedPagesStore.formatTimestamp(snapshot.importedAtMillis)
        val note = if (isSearchQuery != null) {
            " This is the imported snapshot of the page you opened manually for search " +
                "\"${CrestAccessDiagnostics.redactSecrets(isSearchQuery).take(100)}\"; CloudStream's " +
                "automatic search does not browse the site for you."
        } else {
            ""
        }
        val titlePart = snapshot.title.takeIf { it.isNotBlank() }?.let {
            " Title: \"${CrestAccessDiagnostics.redactSecrets(it).take(120)}\"."
        }.orEmpty()
        val cardsPart = if (snapshot.pageType == ImportedPageType.DETAIL) {
            ""
        } else {
            " Video cards: ${snapshot.cardCount}."
        }
        return DiagnosticResult(
            status = AccessStatus.OK_HTML,
            message = "Loaded imported page snapshot ($type).",
            detail = "Source: user-imported WebView snapshot of $safeUrl imported at $importedAt " +
                "(${snapshot.html.length} chars).$titlePart$cardsPart No live HTTP request was made and no browser " +
                "cookies or tokens were used.$note",
            url = safeUrl,
            fromSnapshot = true
        )
    }

    private fun withImportHint(diagnostic: DiagnosticResult, requestedUrl: String): DiagnosticResult {
        val canonical = ImportedPagesStore.canonicalize(requestedUrl)
            ?: CrestParser.normalizeUrl(requestedUrl, baseUrl)
            ?: requestedUrl
        val hint = "No imported page snapshot matches ${CrestAccessDiagnostics.redactSecrets(canonical)}. " +
            "Open Crest Settings → Website Browser → Open UncutMaza Website, complete Cloudflare " +
            "verification manually, navigate to this exact page, and press Import Current Page."
        val detail = listOfNotNull(diagnostic.detail, hint).joinToString(" ")
        return diagnostic.copy(detail = detail)
    }
}
