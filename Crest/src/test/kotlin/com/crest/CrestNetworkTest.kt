package com.crest

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class CrestNetworkTest {
    private val baseUrl = "https://uncutmaza.cc"

    @Test
    fun classify_normalHtml200_returnsOkHtml() {
        val result = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(
                url = "$baseUrl/",
                statusCode = 200,
                contentType = "text/html; charset=UTF-8",
                body = "<html><body><h1>Hello</h1></body></html>"
            )
        )
        assertEquals(AccessStatus.OK_HTML, result.status)
        assertTrue(result.isOk)
        assertEquals(200, result.httpCode)
    }

    @Test
    fun classify_cloudflareChallengeHeaderAndBody_detectedCorrectly() {
        val headerResult = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(
                url = "$baseUrl/",
                statusCode = 403,
                headers = mapOf("cf-mitigated" to "challenge"),
                body = "<html><body>Blocked</body></html>"
            )
        )
        assertEquals(AccessStatus.CHALLENGE_PAGE, headerResult.status)

        val bodyResult = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(
                url = "$baseUrl/",
                statusCode = 503,
                contentType = "text/html",
                body = "<html><head><title>Just a moment...</title></head><body>__cf_chl_opt Cloudflare</body></html>"
            )
        )
        assertEquals(AccessStatus.CHALLENGE_PAGE, bodyResult.status)
    }

    @Test
    fun classify_nonCloudflare403_429_503_areDistinguished() {
        val r403 = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(url = baseUrl, statusCode = 403, body = "<html><body>Access denied</body></html>")
        )
        assertEquals(AccessStatus.HTTP_FORBIDDEN, r403.status)

        val r429 = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(url = baseUrl, statusCode = 429, body = "Rate limited")
        )
        assertEquals(AccessStatus.HTTP_RATE_LIMITED, r429.status)

        val r503 = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(url = baseUrl, statusCode = 503, body = "<html><body>Maintenance</body></html>")
        )
        assertEquals(AccessStatus.HTTP_SERVICE_UNAVAILABLE, r503.status)

        val r404 = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(url = baseUrl, statusCode = 404, body = "Not Found")
        )
        assertEquals(AccessStatus.HTTP_ERROR, r404.status)
        assertEquals(404, r404.httpCode)
    }

    @Test
    fun classify_emptyResponseAndUnexpectedJson() {
        val empty = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(url = baseUrl, statusCode = 200, contentType = "text/html", body = "   ")
        )
        assertEquals(AccessStatus.EMPTY_RESPONSE, empty.status)

        val jsonByHeader = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(
                url = baseUrl,
                statusCode = 200,
                contentType = "application/json",
                body = """{"error":"unauthorized"}"""
            )
        )
        assertEquals(AccessStatus.UNEXPECTED_JSON, jsonByHeader.status)

        val jsonByBody = CrestAccessDiagnostics.classify(
            HttpResponseSnapshot(
                url = baseUrl,
                statusCode = 200,
                contentType = "text/plain",
                body = """[{"id":1}]"""
            )
        )
        assertEquals(AccessStatus.UNEXPECTED_JSON, jsonByBody.status)
    }

    @Test
    fun classifyException_handlesTimeoutAndGenericNetworkError() {
        val timeout = CrestAccessDiagnostics.classifyException(
            url = baseUrl,
            error = SocketTimeoutException("connect timed out")
        )
        assertEquals(AccessStatus.NETWORK_TIMEOUT, timeout.status)

        val ioError = CrestAccessDiagnostics.classifyException(
            url = "$baseUrl/?token=supersecret",
            error = IOException("Connection reset with Authorization: Bearer abc.def.ghi")
        )
        assertEquals(AccessStatus.NETWORK_ERROR, ioError.status)
        assertFalse(ioError.url.orEmpty().contains("supersecret"))
        assertFalse(ioError.message.contains("abc.def.ghi"))
        assertTrue(ioError.message.contains("[REDACTED]"))
    }

    @Test
    fun redactSecrets_andChallengeCookieDetection() {
        val input = "Authorization: Bearer mySecretToken123 Cookie: cf_clearance=xyz https://x.test/?api_key=k999"
        val redacted = CrestAccessDiagnostics.redactSecrets(input)
        assertFalse(redacted.contains("mySecretToken123"))
        assertFalse(redacted.contains("k999"))
        assertTrue(redacted.contains("[REDACTED]"))

        assertTrue(CrestAccessDiagnostics.containsChallengeCookie("cf_clearance=abc"))
        assertTrue(CrestAccessDiagnostics.containsChallengeCookie("__cf_bm=def"))
        assertFalse(CrestAccessDiagnostics.containsChallengeCookie("normal_api_key_123"))
    }

    @Test
    fun networkFetchHtml_rejectsInvalidUrlsAndSkipsChallengeCookies() = runBlocking {
        var capturedHeaders: Map<String, String> = emptyMap()
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int
            ): HttpResponseSnapshot {
                capturedHeaders = headers
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 200,
                    contentType = "text/html",
                    body = "<html><body><p>ok</p></body></html>"
                )
            }
        }

        val network = CrestNetwork(
            transport = transport,
            credentialsProvider = {
                AuthorizedCredentials(
                    apiKey = "cf_clearance=should-not-be-sent",
                    bearerToken = "authorized-token"
                )
            }
        )

        val invalid = network.fetchHtml("javascript:alert(1)")
        assertTrue(invalid is CrestFetchResult.Failure)
        assertEquals(AccessStatus.INVALID_URL, (invalid as CrestFetchResult.Failure).diagnostic.status)

        val valid = network.fetchHtml("$baseUrl/", referer = "$baseUrl/")
        assertTrue(valid is CrestFetchResult.Success)
        assertNull(capturedHeaders["X-API-Key"])
        assertEquals("Bearer authorized-token", capturedHeaders["Authorization"])
    }

    @Test
    fun htmlDataSource_handlesSuccessAndMissingDetailMetadata() = runBlocking {
        val sampleListing = """
            <html><body>
              <a href="/sample" data-title="Sample Video">
                <img class="video-main-thumb" src="data:image/svg+xml,x" data-lazy-src="/thumb.jpg">
              </a>
            </body></html>
        """.trimIndent()
        val missingTitleDetail = "<html><body><p>No entry title here</p></body></html>"

        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int
            ): HttpResponseSnapshot {
                val body = if (url.contains("/detail")) missingTitleDetail else sampleListing
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 200,
                    contentType = "text/html",
                    body = body
                )
            }
        }

        val source = HtmlCrestDataSource(CrestNetwork(transport), baseUrl)

        val homepage = source.fetchHomepage(1)
        assertTrue(homepage is CrestSourceResult.Success)
        assertEquals(1, (homepage as CrestSourceResult.Success).data.size)

        val search = source.search("test")
        assertTrue(search is CrestSourceResult.Success)
        assertEquals("Sample Video", (search as CrestSourceResult.Success).data.first().title)

        val detail = source.fetchDetail("$baseUrl/detail")
        assertTrue(detail is CrestSourceResult.Failure)
        assertEquals(AccessStatus.EMPTY_RESPONSE, (detail as CrestSourceResult.Failure).diagnostic.status)
    }
}
