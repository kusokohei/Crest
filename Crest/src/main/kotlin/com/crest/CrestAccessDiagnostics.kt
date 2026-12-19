package com.crest

import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException

/**
 * Classification of an HTTP request outcome for diagnostics and UI display.
 * Kept pure-Kotlin (no Android deps) so all rules can be unit-tested cleanly.
 */
enum class AccessStatus {
    OK_HTML,
    CHALLENGE_PAGE,
    HTTP_FORBIDDEN,
    HTTP_RATE_LIMITED,
    HTTP_SERVICE_UNAVAILABLE,
    HTTP_ERROR,
    EMPTY_RESPONSE,
    PARSING_ERROR,
    UNEXPECTED_JSON,
    NETWORK_TIMEOUT,
    NETWORK_ERROR,
    INVALID_URL,
    SNAPSHOT_EXPIRED
}

/**
 * Minimal snapshot of an HTTP response decoupled from NiceHttp/OkHttp.
 */
data class HttpResponseSnapshot(
    val url: String,
    val statusCode: Int,
    val contentType: String? = null,
    val body: String = "",
    val headers: Map<String, String> = emptyMap()
)

/**
 * One observed redirect hop. URLs are redacted before they enter a [TrafficDiagnostic].
 */
data class RedirectHop(
    val statusCode: Int,
    val fromUrl: String,
    val toUrl: String
)

/**
 * Sanitized, allow-listed traffic diagnostics. Never contains request headers, response
 * bodies, cookies, clearance tokens, authorization values, API keys, or session credentials.
 * All URLs are redacted before construction.
 */
data class TrafficDiagnostic(
    val method: String,
    val requestUrl: String,
    val statusCode: Int? = null,
    val contentType: String? = null,
    val server: String? = null,
    val cfMitigated: String? = null,
    val cfRay: String? = null,
    val finalUrl: String? = null,
    val redirects: List<RedirectHop> = emptyList(),
    val classification: AccessStatus
) {
    /**
     * Deterministic sanitized text used for Technical Details and Copy Diagnostics.
     */
    fun format(): String = buildString {
        append("Method: ").append(method).append('\n')
        append("Request URL: ").append(requestUrl).append('\n')
        append("HTTP Status: ").append(statusCode?.toString() ?: "(no response)").append('\n')
        append("Content-Type: ").append(contentType ?: "(not present)").append('\n')
        append("Server: ").append(server ?: "(not present)").append('\n')
        append("CF-Mitigated: ").append(cfMitigated ?: "(not present)").append('\n')
        append("CF-Ray: ").append(cfRay ?: "(not present)").append('\n')
        append("Final URL: ").append(finalUrl ?: "(none)").append('\n')
        if (redirects.isNotEmpty()) {
            append("Redirects:\n")
            for (hop in redirects) {
                append("  ").append(hop.statusCode).append(": ")
                    .append(hop.fromUrl).append(" -> ").append(hop.toUrl).append('\n')
            }
        }
        append("Classification: ").append(classification.name)
    }
}

/**
 * Safe diagnostic summary. Messages are always passed through [CrestAccessDiagnostics.redactSecrets]
 * so tokens, API keys, or cookies are never exposed in logs or UI.
 */
data class DiagnosticResult(
    val status: AccessStatus,
    val httpCode: Int? = null,
    val message: String,
    val detail: String? = null,
    val url: String? = null,
    val traffic: TrafficDiagnostic? = null,
    /** True when the result came from a user-imported snapshot rather than live HTTP. */
    val fromSnapshot: Boolean = false
) {
    val isOk: Boolean get() = status == AccessStatus.OK_HTML
}

object CrestAccessDiagnostics {
    private val BEARER_REGEX = Regex("""(?i)\b(bearer\s+)[a-zA-Z0-9._\-~+/]+=*""")
    private val HEADER_SECRET_REGEX = Regex(
        """(?i)\b(authorization|cookie|set-cookie|x-api-key|x-auth-token)\s*:\s*[^\r\n,;]+"""
    )
    private val URL_USER_INFO_REGEX = Regex("""(?i)\b(https?://)[^/\s@]+@""")
    private val QUERY_SECRET_REGEX = Regex(
        """(?i)([?&](?:api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|auth(?:orization|_token)?|token|secret|password|passwd|session(?:_id)?|cf_clearance|__cf_bm|clearance)=)[^&\s#]+"""
    )
    private val CF_CHALLENGE_BODY_MARKERS = listOf(
        "cf-browser-verification",
        "__cf_chl_",
        "challenge-platform",
        "cf-turnstile",
        "<title>just a moment...</title>",
        "attention required! | cloudflare",
        "enable javascript and cookies to continue"
    )

    /**
     * Classifies an [HttpResponseSnapshot] without assuming every 403 or 503 is Cloudflare.
     */
    fun classify(response: HttpResponseSnapshot): DiagnosticResult {
        val safeUrl = redactSecrets(response.url)
        val trimmedBody = response.body.trim()
        val lowerBody = trimmedBody.lowercase()
        val lowerContentType = response.contentType.orEmpty().lowercase()

        if (isCloudflareChallenge(response.headers, lowerBody)) {
            return DiagnosticResult(
                status = AccessStatus.CHALLENGE_PAGE,
                httpCode = response.statusCode,
                message = "Cloudflare challenge page detected (HTTP ${response.statusCode}).",
                detail = "This is an access failure before the site HTML was returned, not a parsing error. Crest does not bypass anti-bot challenges. Adjust access rules on your origin or use an authorized API endpoint.",
                url = safeUrl
            )
        }

        when (response.statusCode) {
            403 -> return DiagnosticResult(
                status = AccessStatus.HTTP_FORBIDDEN,
                httpCode = 403,
                message = "HTTP 403 Forbidden — access was denied by the server.",
                detail = "This is not confirmed as a Cloudflare challenge. Check server permissions or API credentials.",
                url = safeUrl
            )

            429 -> return DiagnosticResult(
                status = AccessStatus.HTTP_RATE_LIMITED,
                httpCode = 429,
                message = "HTTP 429 Too Many Requests — rate limit reached.",
                detail = "Wait before retrying or reduce request frequency.",
                url = safeUrl
            )

            503 -> return DiagnosticResult(
                status = AccessStatus.HTTP_SERVICE_UNAVAILABLE,
                httpCode = 503,
                message = "HTTP 503 Service Unavailable — server temporarily unavailable.",
                detail = "This is not confirmed as a Cloudflare challenge.",
                url = safeUrl
            )
        }

        if (response.statusCode !in 200..299) {
            return DiagnosticResult(
                status = AccessStatus.HTTP_ERROR,
                httpCode = response.statusCode,
                message = "HTTP ${response.statusCode} error returned by server.",
                url = safeUrl
            )
        }

        if (trimmedBody.isEmpty()) {
            return DiagnosticResult(
                status = AccessStatus.EMPTY_RESPONSE,
                httpCode = response.statusCode,
                message = "Server returned HTTP ${response.statusCode} with an empty response body.",
                url = safeUrl
            )
        }

        if (looksLikeJson(lowerContentType, trimmedBody)) {
            return DiagnosticResult(
                status = AccessStatus.UNEXPECTED_JSON,
                httpCode = response.statusCode,
                message = "Unexpected JSON response received where HTML was expected.",
                detail = "Configure an authorized JSON parser if this endpoint is an API.",
                url = safeUrl
            )
        }

        return DiagnosticResult(
            status = AccessStatus.OK_HTML,
            httpCode = response.statusCode,
            message = "OK — received HTML response (HTTP ${response.statusCode}, ${trimmedBody.length} chars).",
            url = safeUrl
        )
    }

    /**
     * Classifies a thrown exception without leaking credentials in the message.
     */
    fun classifyException(url: String?, error: Throwable): DiagnosticResult {
        val safeUrl = url?.let(::redactSecrets)
        val rawMessage = error.message.orEmpty()
        val safeDetail = redactSecrets(rawMessage).ifBlank { error.javaClass.simpleName }
        val isTimeout = error is SocketTimeoutException ||
            error is TimeoutException ||
            rawMessage.contains("timed out", ignoreCase = true) ||
            rawMessage.contains("timeout", ignoreCase = true)

        return if (isTimeout) {
            DiagnosticResult(
                status = AccessStatus.NETWORK_TIMEOUT,
                message = "Request timed out.",
                detail = safeDetail,
                url = safeUrl
            )
        } else {
            DiagnosticResult(
                status = AccessStatus.NETWORK_ERROR,
                message = "Network error: $safeDetail",
                detail = error.javaClass.simpleName,
                url = safeUrl
            )
        }
    }

    /**
     * Builds a sanitized traffic record using only allow-listed fields:
     * method, redacted URLs, status, Content-Type, Server, CF-Mitigated, CF-Ray,
     * manually observed redirect hops, and classification.
     */
    fun buildTrafficDiagnostic(
        method: String,
        requestUrl: String,
        response: HttpResponseSnapshot?,
        redirects: List<RedirectHop> = emptyList(),
        classification: AccessStatus
    ): TrafficDiagnostic {
        val headers = response?.headers.orEmpty()
        return TrafficDiagnostic(
            method = sanitizeHeaderValue(method) ?: "GET",
            requestUrl = redactSecrets(requestUrl),
            statusCode = response?.statusCode,
            contentType = sanitizeHeaderValue(
                response?.contentType ?: headerValue(headers, "Content-Type")
            ),
            server = sanitizeHeaderValue(headerValue(headers, "Server")),
            cfMitigated = sanitizeHeaderValue(headerValue(headers, "CF-Mitigated")),
            cfRay = sanitizeHeaderValue(headerValue(headers, "CF-Ray")),
            finalUrl = response?.url?.takeIf { it.isNotBlank() }?.let(::redactSecrets),
            redirects = redirects.map {
                RedirectHop(
                    statusCode = it.statusCode,
                    fromUrl = redactSecrets(it.fromUrl),
                    toUrl = redactSecrets(it.toUrl)
                )
            },
            classification = classification
        )
    }

    /**
     * Redacts common authorization headers, bearer tokens, cookies, URL user-info,
     * and secret query parameters.
     */
    fun redactSecrets(input: String?): String {
        if (input.isNullOrEmpty()) return ""
        return input
            .replace(URL_USER_INFO_REGEX, "$1[REDACTED]@")
            .replace(BEARER_REGEX, "$1[REDACTED]")
            .replace(HEADER_SECRET_REGEX, "$1: [REDACTED]")
            .replace(QUERY_SECRET_REGEX, "$1[REDACTED]")
    }

    private fun headerValue(headers: Map<String, String>, name: String): String? {
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private fun sanitizeHeaderValue(value: String?): String? {
        val cleaned = value
            ?.replace(Regex("""[\r\n\t\u0000-\u001F\u007F]+"""), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return redactSecrets(cleaned).take(200)
    }

    /**
     * Rejects Cloudflare challenge-clearance cookies so Crest never stores or replays them.
     */
    fun containsChallengeCookie(value: String?): Boolean {
        val lower = value?.lowercase().orEmpty()
        return lower.contains("cf_clearance") || lower.contains("__cf_bm")
    }

    private fun isCloudflareChallenge(headers: Map<String, String>, lowerBody: String): Boolean {
        val cfMitigated = headers.entries.firstOrNull {
            it.key.equals("cf-mitigated", ignoreCase = true)
        }?.value?.lowercase().orEmpty()
        if (cfMitigated.contains("challenge")) return true

        val matchedMarkers = CF_CHALLENGE_BODY_MARKERS.count { lowerBody.contains(it) }
        return matchedMarkers >= 1 && (
            lowerBody.contains("cloudflare") ||
                lowerBody.contains("__cf_chl_") ||
                lowerBody.contains("cf-browser-verification") ||
                lowerBody.contains("challenge-platform") ||
                lowerBody.contains("cf-turnstile")
            )
    }

    private fun looksLikeJson(lowerContentType: String, trimmedBody: String): Boolean {
        if (lowerContentType.contains("application/json") || lowerContentType.contains("+json")) {
            return true
        }
        val first = trimmedBody.firstOrNull() ?: return false
        val last = trimmedBody.lastOrNull() ?: return false
        return (first == '{' && last == '}') || (first == '[' && last == ']')
    }
}
