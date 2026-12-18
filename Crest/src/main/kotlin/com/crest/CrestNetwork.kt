package com.crest

import com.lagradost.cloudstream3.app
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
        timeoutSeconds: Int
    ): HttpResponseSnapshot
}

/**
 * Default transport backed by CloudStream's standard NiceHttp/OkHttp client.
 * Performs normal HTTPS requests with redirects enabled and no anti-bot evasion.
 */
object CloudStreamHttpTransport : CrestHttpTransport {
    override suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Int
    ): HttpResponseSnapshot {
        val response = app.get(
            url = url,
            headers = headers,
            allowRedirects = true,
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
 * Keeps HTTP access, standard headers, timeouts, and diagnostics separate from [CrestParser].
 */
class CrestNetwork(
    private val transport: CrestHttpTransport = CloudStreamHttpTransport,
    private val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    private val credentialsProvider: () -> AuthorizedCredentials = { AuthorizedCredentials() }
) {
    /**
     * Fetches an HTML page using normal HTTPS headers and classifies the response.
     */
    suspend fun fetchHtml(url: String, referer: String? = null): CrestFetchResult {
        if (!isValidHttpUrl(url)) {
            return CrestFetchResult.Failure(
                DiagnosticResult(
                    status = AccessStatus.INVALID_URL,
                    message = "Invalid HTTP/HTTPS URL.",
                    url = CrestAccessDiagnostics.redactSecrets(url)
                )
            )
        }

        val headers = buildHeaders(referer)
        return try {
            val snapshot = transport.get(url, headers, timeoutSeconds)
            val diagnostic = CrestAccessDiagnostics.classify(snapshot)
            if (diagnostic.isOk) {
                CrestFetchResult.Success(snapshot, diagnostic)
            } else {
                CrestFetchResult.Failure(diagnostic)
            }
        } catch (t: Throwable) {
            CrestFetchResult.Failure(CrestAccessDiagnostics.classifyException(url, t))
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
     * credentials. Never attaches Cloudflare challenge-clearance cookies.
     */
    fun buildHeaders(referer: String? = null): Map<String, String> {
        val headers = linkedMapOf(
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        if (!referer.isNullOrBlank() && isValidHttpUrl(referer)) {
            headers["Referer"] = referer.trim()
        }

        val creds = credentialsProvider()
        val apiKey = creds.apiKey?.trim().orEmpty()
        if (apiKey.isNotEmpty() && !CrestAccessDiagnostics.containsChallengeCookie(apiKey)) {
            headers["X-API-Key"] = apiKey
        }
        val bearerToken = creds.bearerToken?.trim().orEmpty()
        if (bearerToken.isNotEmpty() && !CrestAccessDiagnostics.containsChallengeCookie(bearerToken)) {
            headers["Authorization"] = "Bearer $bearerToken"
        }

        return headers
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

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 15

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
