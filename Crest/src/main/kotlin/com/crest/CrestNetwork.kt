package com.crest

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI

/**
 * Result returned by [CrestNetwork] operations.
 */
sealed class CrestFetchResult {
    data class Success(
        val response: HttpResponseSnapshot,
        val diagnostic: DiagnosticResult
    ) : CrestFetchResult() {
        fun asDocument(baseUrl: String): Document = Jsoup.parse(response.body, baseUrl)
    }

    data class Failure(
        val diagnostic: DiagnosticResult
    ) : CrestFetchResult()
}

/**
 * Small abstraction over the HTTP client so unit tests can inject deterministic
 * mock responses without performing real network requests.
 */
interface CrestHttpTransport {
    suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Int,
        allowRedirects: Boolean = true
    ): HttpResponseSnapshot
}

/**
 * Default transport backed by CloudStream's standard NiceHttp/OkHttp client.
 * Performs normal HTTPS requests with no anti-bot evasion.
 */
object CloudStreamHttpTransport : CrestHttpTransport {
    override suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Int,
        allowRedirects: Boolean
    ): HttpResponseSnapshot {
        val response = app.get(
            url = url,
            headers = headers,
            allowRedirects = allowRedirects,
            timeout = timeoutSeconds.toLong()
        )
        val headerMap = mutableMapOf<String, String>()
        for (name in response.headers.names()) {
            val value = response.headers[name] ?: continue
            headerMap[name] = value
        }
        val contentType = response.headers["content-type"] ?: response.headers["Content-Type"]
        return HttpResponseSnapshot(
            url = response.url.ifBlank { url },
            statusCode = response.code,
            contentType = contentType,
            body = response.text,
            headers = headerMap
        )
    }
}

/**
 * Centralized networking layer for Crest.
 * Keeps HTTP access, standard headers, timeouts, redirect security, and diagnostics
 * separate from [CrestParser].
 */
class CrestNetwork(
    private val transport: CrestHttpTransport = CloudStreamHttpTransport,
    private val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    private val credentialsProvider: () -> AuthorizedCredentials = { AuthorizedCredentials() }
) {
    /**
     * Fetches an HTML page using normal HTTPS headers and classifies the response.
     *
     * For requests carrying authorized API credentials (`X-API-Key` or `Authorization`),
     * automatic redirects are disabled and followed manually so custom credential headers
     * are stripped on any cross-origin redirect. Unauthenticated HTML requests keep
     * standard automatic redirect behavior unchanged.
     */
    suspend fun fetchHtml(url: String, referer: String? = null): CrestFetchResult {
        if (!isValidHttpUrl(url)) {
            val diagnostic = DiagnosticResult(
                status = AccessStatus.INVALID_URL,
                message = "Invalid HTTP/HTTPS URL.",
                url = CrestAccessDiagnostics.redactSecrets(url)
            )
            return CrestFetchResult.Failure(
                diagnostic.copy(
                    traffic = CrestAccessDiagnostics.buildTrafficDiagnostic(
                        method = "GET",
                        requestUrl = url,
                        response = null,
                        classification = diagnostic.status
                    )
                )
            )
        }

        val initialHeaders = buildHeaders(url = url, referer = referer)
        val carriesCredentials = hasCredentialHeaders(initialHeaders)

        return try {
            val outcome = if (carriesCredentials) {
                executeWithSafeRedirects(url, initialHeaders)
            } else {
                RedirectOutcome.Response(
                    transport.get(url, initialHeaders, timeoutSeconds, allowRedirects = true)
                )
            }

            val finalResponse = when (outcome) {
                is RedirectOutcome.Failure -> {
                    val diagnostic = outcome.diagnostic.copy(
                        traffic = CrestAccessDiagnostics.buildTrafficDiagnostic(
                            method = "GET",
                            requestUrl = url,
                            response = outcome.snapshot,
                            redirects = outcome.redirects,
                            classification = outcome.diagnostic.status
                        )
                    )
                    return CrestFetchResult.Failure(diagnostic)
                }
                is RedirectOutcome.Response -> outcome.snapshot
            }
            val redirects = outcome.redirects
            val classified = CrestAccessDiagnostics.classify(finalResponse)
            val diagnostic = classified.copy(
                traffic = CrestAccessDiagnostics.buildTrafficDiagnostic(
                    method = "GET",
                    requestUrl = url,
                    response = finalResponse,
                    redirects = redirects,
                    classification = classified.status
                )
            )
            if (diagnostic.isOk) {
                CrestFetchResult.Success(finalResponse, diagnostic)
            } else {
                CrestFetchResult.Failure(diagnostic)
            }
        } catch (cancel: CancellationException) {
            // Coroutine cancellation must propagate so callers stop cleanly.
            throw cancel
        } catch (t: Throwable) {
            val diagnostic = CrestAccessDiagnostics.classifyException(url, t)
            CrestFetchResult.Failure(
                diagnostic.copy(
                    traffic = CrestAccessDiagnostics.buildTrafficDiagnostic(
                        method = "GET",
                        requestUrl = url,
                        response = null,
                        classification = diagnostic.status
                    )
                )
            )
        }
    }

    /**
     * Runs a read-only connectivity check against [baseUrl] and returns a redacted diagnostic.
     */
    suspend fun testConnection(baseUrl: String): DiagnosticResult {
        return when (val result = fetchHtml(baseUrl, referer = null)) {
            is CrestFetchResult.Success -> result.diagnostic
            is CrestFetchResult.Failure -> result.diagnostic
        }
    }

    /**
     * Builds consistent standard request headers plus optional website-owner-authorized
     * credentials. Credentials are attached ONLY when the request targets the configured
     * `apiBaseUrl` origin (same scheme, host, and effective port). Never attaches
     * Cloudflare challenge-clearance cookies.
     */
    fun buildHeaders(url: String? = null, referer: String? = null): Map<String, String> {
        val headers = linkedMapOf(
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        if (!referer.isNullOrBlank() && isValidHttpUrl(referer)) {
            headers["Referer"] = referer.trim()
        }

        val creds = credentialsProvider()
        // Credentials are attached only for a valid HTTPS API base URL on the exact same origin.
        val shouldAttachApiCreds = !url.isNullOrBlank() &&
            isValidHttpsUrl(creds.apiBaseUrl) &&
            isSameOrigin(url, creds.apiBaseUrl.orEmpty())

        if (shouldAttachApiCreds) {
            val apiKey = creds.apiKey?.trim().orEmpty()
            if (apiKey.isNotEmpty() && !CrestAccessDiagnostics.containsChallengeCookie(apiKey)) {
                headers["X-API-Key"] = apiKey
            }
            val bearerToken = creds.bearerToken?.trim().orEmpty()
            if (bearerToken.isNotEmpty() && !CrestAccessDiagnostics.containsChallengeCookie(bearerToken)) {
                headers["Authorization"] = "Bearer $bearerToken"
            }
        }

        return headers
    }

    private suspend fun executeWithSafeRedirects(
        startUrl: String,
        startHeaders: Map<String, String>
    ): RedirectOutcome {
        var currentUrl = startUrl
        var currentHeaders = startHeaders
        val visited = mutableSetOf(startUrl)
        val observedRedirects = mutableListOf<RedirectHop>()
        var redirectCount = 0

        while (true) {
            val response = transport.get(
                url = currentUrl,
                headers = currentHeaders,
                timeoutSeconds = timeoutSeconds,
                allowRedirects = false
            )

            if (response.statusCode !in REDIRECT_STATUS_CODES) {
                return RedirectOutcome.Response(response, observedRedirects.toList())
            }

            if (redirectCount >= MAX_REDIRECTS) {
                return RedirectOutcome.Failure(
                    diagnostic = DiagnosticResult(
                        status = AccessStatus.HTTP_ERROR,
                        httpCode = response.statusCode,
                        message = "Too many redirects (limit $MAX_REDIRECTS).",
                        url = CrestAccessDiagnostics.redactSecrets(currentUrl)
                    ),
                    snapshot = response,
                    redirects = observedRedirects.toList()
                )
            }

            val rawLocation = findHeader(response.headers, "Location")
            if (rawLocation.isNullOrBlank()) {
                return RedirectOutcome.Failure(
                    diagnostic = DiagnosticResult(
                        status = AccessStatus.HTTP_ERROR,
                        httpCode = response.statusCode,
                        message = "Redirect response (HTTP ${response.statusCode}) missing Location header.",
                        url = CrestAccessDiagnostics.redactSecrets(currentUrl)
                    ),
                    snapshot = response,
                    redirects = observedRedirects.toList()
                )
            }

            val nextUrl = resolveRedirectUrl(rawLocation, currentUrl)
                ?: return RedirectOutcome.Failure(
                    diagnostic = DiagnosticResult(
                        status = AccessStatus.INVALID_URL,
                        httpCode = response.statusCode,
                        message = "Redirect Location is invalid or uses an unsupported scheme.",
                        url = CrestAccessDiagnostics.redactSecrets(rawLocation)
                    ),
                    snapshot = response,
                    redirects = observedRedirects.toList()
                )

            if (!visited.add(nextUrl)) {
                observedRedirects.add(RedirectHop(response.statusCode, currentUrl, nextUrl))
                return RedirectOutcome.Failure(
                    diagnostic = DiagnosticResult(
                        status = AccessStatus.HTTP_ERROR,
                        httpCode = response.statusCode,
                        message = "Redirect loop detected.",
                        url = CrestAccessDiagnostics.redactSecrets(nextUrl)
                    ),
                    snapshot = response,
                    redirects = observedRedirects.toList()
                )
            }

            observedRedirects.add(RedirectHop(response.statusCode, currentUrl, nextUrl))

            // Preserve credential headers ONLY on the exact same origin (scheme, host, port).
            if (!isSameOrigin(nextUrl, currentUrl)) {
                currentHeaders = stripCredentialHeaders(currentHeaders)
            }

            currentUrl = nextUrl
            redirectCount++
        }
    }

    internal fun resolveRedirectUrl(rawLocation: String, baseUrl: String): String? {
        val trimmed = rawLocation.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("about:", ignoreCase = true)
        ) {
            return null
        }

        return try {
            val resolved = URI(baseUrl.trim()).resolve(trimmed)
            val candidate = resolved.toString()
            if (isValidHttpUrl(candidate)) candidate else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal fun isSameOrigin(targetUrl: String, apiBaseUrl: String): Boolean {
        return try {
            val target = URI(targetUrl.trim())
            val api = URI(apiBaseUrl.trim())
            val targetScheme = target.scheme?.lowercase() ?: return false
            val apiScheme = api.scheme?.lowercase() ?: return false
            if (targetScheme != apiScheme) return false
            val targetHost = target.host?.lowercase() ?: return false
            val apiHost = api.host?.lowercase() ?: return false
            if (targetHost != apiHost) return false
            effectivePort(target) == effectivePort(api)
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port != -1) return uri.port
        return when (uri.scheme?.lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
    }

    private fun hasCredentialHeaders(headers: Map<String, String>): Boolean {
        return headers.keys.any { key ->
            key.equals(HEADER_API_KEY, ignoreCase = true) ||
                key.equals(HEADER_AUTHORIZATION, ignoreCase = true)
        }
    }

    private fun stripCredentialHeaders(headers: Map<String, String>): Map<String, String> {
        return headers.filterKeys { key ->
            !key.equals(HEADER_API_KEY, ignoreCase = true) &&
                !key.equals(HEADER_AUTHORIZATION, ignoreCase = true)
        }
    }

    private fun findHeader(headers: Map<String, String>, name: String): String? {
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private fun isValidHttpUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase()
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private sealed class RedirectOutcome {
        data class Response(
            val snapshot: HttpResponseSnapshot,
            val redirects: List<RedirectHop> = emptyList()
        ) : RedirectOutcome()

        data class Failure(
            val diagnostic: DiagnosticResult,
            val snapshot: HttpResponseSnapshot? = null,
            val redirects: List<RedirectHop> = emptyList()
        ) : RedirectOutcome()
    }

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 15
        const val MAX_REDIRECTS = 5
        private const val HEADER_API_KEY = "X-API-Key"
        private const val HEADER_AUTHORIZATION = "Authorization"
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        /**
         * Requires an absolute HTTPS URL with a host and no embedded user-info.
         * Credentials must never be attached to a plain-HTTP or malformed API base URL.
         */
        fun isValidHttpsUrl(rawUrl: String?): Boolean {
            val trimmed = rawUrl?.trim().orEmpty()
            if (trimmed.isEmpty()) return false
            return try {
                val uri = URI(trimmed)
                uri.scheme?.equals("https", ignoreCase = true) == true &&
                    !uri.host.isNullOrBlank() &&
                    uri.rawUserInfo == null
            } catch (_: IllegalArgumentException) {
                false
            }
        }

        fun default(): CrestNetwork = CrestNetwork(
            transport = CloudStreamHttpTransport,
            timeoutSeconds = DEFAULT_TIMEOUT_SECONDS,
            credentialsProvider = { CrestSettings.readCredentials() }
        )
    }
}

/**
 * Optional website-owner-authorized credentials.
 * Never used for Cloudflare challenge-clearance cookies.
 */
data class AuthorizedCredentials(
    val apiBaseUrl: String? = null,
    val apiKey: String? = null,
    val bearerToken: String? = null
)
