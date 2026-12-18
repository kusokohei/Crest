package com.crest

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
    suspend fun fetchHomepage(page: Int): CrestSourceResult<List<ParsedItem>>
    suspend fun search(query: String): CrestSourceResult<List<ParsedItem>>
    suspend fun fetchDetail(url: String): CrestSourceResult<ParsedDetail>
    suspend fun fetchVideoSources(url: String): CrestSourceResult<List<ParsedVideoSource>>
}

/**
 * Default HTML-backed data source using [CrestNetwork] and the verified
 * selectors in [CrestParser].
 */
class HtmlCrestDataSource(
    private val network: CrestNetwork,
    private val baseUrl: String
) : CrestDataSource {
    override suspend fun fetchHomepage(page: Int): CrestSourceResult<List<ParsedItem>> {
        val pageUrl = if (page <= 1) "${baseUrl.trimEnd('/')}/" else "${baseUrl.trimEnd('/')}/page/$page"
        return when (val result = network.fetchHtml(pageUrl)) {
            is CrestFetchResult.Success -> {
                val items = CrestParser.parseListing(result.asDocument(baseUrl), baseUrl)
                CrestSourceResult.Success(items, result.diagnostic)
            }

            is CrestFetchResult.Failure -> CrestSourceResult.Failure(result.diagnostic)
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

        return when (val result = network.fetchHtml(searchUrl, referer = "${baseUrl.trimEnd('/')}/")) {
            is CrestFetchResult.Success -> {
                val items = CrestParser.parseListing(result.asDocument(baseUrl), baseUrl)
                CrestSourceResult.Success(items, result.diagnostic)
            }

            is CrestFetchResult.Failure -> CrestSourceResult.Failure(result.diagnostic)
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

        return when (val result = network.fetchHtml(absoluteUrl, referer = "${baseUrl.trimEnd('/')}/")) {
            is CrestFetchResult.Success -> {
                val detail = CrestParser.parseDetail(result.asDocument(absoluteUrl), absoluteUrl)
                    ?: return CrestSourceResult.Failure(
                        DiagnosticResult(
                            status = AccessStatus.EMPTY_RESPONSE,
                            httpCode = result.response.statusCode,
                            message = "Detail page did not contain expected metadata (missing h1.entry-title).",
                            url = CrestAccessDiagnostics.redactSecrets(absoluteUrl)
                        )
                    )
                CrestSourceResult.Success(detail, result.diagnostic)
            }

            is CrestFetchResult.Failure -> CrestSourceResult.Failure(result.diagnostic)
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

        return when (val result = network.fetchHtml(absoluteUrl, referer = "${baseUrl.trimEnd('/')}/")) {
            is CrestFetchResult.Success -> {
                val sources = CrestParser.parseVideoSources(result.asDocument(absoluteUrl), absoluteUrl)
                CrestSourceResult.Success(sources, result.diagnostic)
            }

            is CrestFetchResult.Failure -> CrestSourceResult.Failure(result.diagnostic)
        }
    }
}
