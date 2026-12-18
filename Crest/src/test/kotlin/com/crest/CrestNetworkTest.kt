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
                timeoutSeconds: Int,
                allowRedirects: Boolean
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
                    apiBaseUrl = "https://api.example.com",
                    apiKey = "cf_clearance=should-not-be-sent",
                    bearerToken = "authorized-token"
                )
            }
        )

        val invalid = network.fetchHtml("javascript:alert(1)")
        assertTrue(invalid is CrestFetchResult.Failure)
        assertEquals(AccessStatus.INVALID_URL, (invalid as CrestFetchResult.Failure).diagnostic.status)

        // Original HTML origin must NOT receive authorized API credentials.
        val htmlResult = network.fetchHtml("$baseUrl/", referer = "$baseUrl/")
        assertTrue(htmlResult is CrestFetchResult.Success)
        assertNull(capturedHeaders["X-API-Key"])
        assertNull(capturedHeaders["Authorization"])

        // Configured API origin receives authorized Bearer token, still rejects challenge cookies.
        val apiResult = network.fetchHtml("https://api.example.com/v1/catalog")
        assertTrue(apiResult is CrestFetchResult.Success)
        assertNull(capturedHeaders["X-API-Key"])
        assertEquals("Bearer authorized-token", capturedHeaders["Authorization"])
    }

    @Test
    fun dataSourceSelector_switchesModeWithoutSilentFallback() = runBlocking {
        var transportCalls = 0
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                transportCalls++
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 200,
                    contentType = "text/html",
                    body = "<html><body></body></html>"
                )
            }
        }
        val network = CrestNetwork(transport)

        val htmlSource = CrestDataSourceSelector.select(
            network = network,
            htmlBaseUrl = baseUrl,
            credentials = AuthorizedCredentials()
        )
        assertEquals(DataSourceMode.ORIGINAL_HTML, htmlSource.mode)

        val apiSource = CrestDataSourceSelector.select(
            network = network,
            htmlBaseUrl = baseUrl,
            credentials = AuthorizedCredentials(apiBaseUrl = "https://api.example.com")
        )
        assertEquals(DataSourceMode.AUTHORIZED_API_UNCONFIGURED, apiSource.mode)

        val result = apiSource.fetchHomepage(1)
        assertTrue(result is CrestSourceResult.Failure)
        assertEquals(0, transportCalls)
    }

    @Test
    fun settings_persistsClearsAndRejectsChallengeCookies() {
        val data = mutableMapOf<String, String>()
        val fakeStore = object : CrestKeyValueStore {
            override fun getString(key: String): String? = data[key]
            override fun putString(key: String, value: String) {
                data[key] = value
            }
            override fun clear() {
                data.clear()
            }
        }
        CrestSettings.initForTest(fakeStore)

        val rejected = CrestSettings.saveCredentials(
            apiBaseUrl = "https://api.example.com",
            apiKey = "cf_clearance=nope",
            bearerToken = "tok123"
        )
        assertTrue(rejected != null)
        assertNull(CrestSettings.readCredentials().apiBaseUrl)

        val saved = CrestSettings.saveCredentials(
            apiBaseUrl = " https://api.example.com ",
            apiKey = "key123",
            bearerToken = "tok123"
        )
        assertNull(saved)
        val creds = CrestSettings.readCredentials()
        assertEquals("https://api.example.com", creds.apiBaseUrl)
        assertEquals("key123", creds.apiKey)
        assertEquals("tok123", creds.bearerToken)
        assertFalse(CrestSettings.redactedSummary(creds).contains("key123"))
        assertFalse(CrestSettings.redactedSummary(creds).contains("tok123"))

        CrestSettings.setLastStatus(
            DiagnosticResult(
                status = AccessStatus.HTTP_FORBIDDEN,
                httpCode = 403,
                message = "Denied with Bearer secret999"
            )
        )
        assertFalse(CrestSettings.getLastStatus().contains("secret999"))
        assertTrue(CrestSettings.getLastStatus().contains("[REDACTED]"))

        CrestSettings.clear()
        assertNull(CrestSettings.readCredentials().apiBaseUrl)
        assertEquals("Not tested yet.", CrestSettings.getLastStatus())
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
                timeoutSeconds: Int,
                allowRedirects: Boolean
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

    @Test
    fun redirects_sameOriginPreservesCredentialsAndUsesManualMode() = runBlocking {
        val requests = mutableListOf<Triple<String, Map<String, String>, Boolean>>()
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                requests.add(Triple(url, headers, allowRedirects))
                return if (url == "https://api.example.com/start") {
                    HttpResponseSnapshot(
                        url = url,
                        statusCode = 302,
                        headers = mapOf("Location" to "/v2/final")
                    )
                } else {
                    HttpResponseSnapshot(
                        url = url,
                        statusCode = 200,
                        contentType = "text/html",
                        body = "<html><body>ok</body></html>"
                    )
                }
            }
        }

        val network = CrestNetwork(
            transport = transport,
            credentialsProvider = {
                AuthorizedCredentials(
                    apiBaseUrl = "https://api.example.com",
                    apiKey = "secret-api-key",
                    bearerToken = "secret-bearer"
                )
            }
        )

        val result = network.fetchHtml("https://api.example.com/start")
        assertTrue(result is CrestFetchResult.Success)
        assertEquals(2, requests.size)
        assertFalse(requests[0].third)
        assertFalse(requests[1].third)
        assertEquals("https://api.example.com/v2/final", requests[1].first)
        assertEquals("secret-api-key", requests[1].second["X-API-Key"])
        assertEquals("Bearer secret-bearer", requests[1].second["Authorization"])
    }

    @Test
    fun redirects_crossOriginStripsBothApiKeyAndAuthorization() = runBlocking {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                requests.add(url to headers)
                return if (url.startsWith("https://api.example.com")) {
                    HttpResponseSnapshot(
                        url = url,
                        statusCode = 307,
                        headers = mapOf("location" to "https://other.example.net/landing")
                    )
                } else {
                    HttpResponseSnapshot(
                        url = url,
                        statusCode = 200,
                        contentType = "text/html",
                        body = "<html><body>external</body></html>"
                    )
                }
            }
        }

        val network = CrestNetwork(
            transport = transport,
            credentialsProvider = {
                AuthorizedCredentials(
                    apiBaseUrl = "https://api.example.com",
                    apiKey = "secret-api-key",
                    bearerToken = "secret-bearer"
                )
            }
        )

        val result = network.fetchHtml("https://api.example.com/protected")
        assertTrue(result is CrestFetchResult.Success)
        assertEquals(2, requests.size)
        assertEquals("secret-api-key", requests[0].second["X-API-Key"])
        assertNull(requests[1].second["X-API-Key"])
        assertNull(requests[1].second["Authorization"])
    }

    @Test
    fun redirects_detectsLoopAndExceedingLimit() = runBlocking {
        val loopTransport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                val next = if (url.endsWith("/a")) "/b" else "/a"
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 302,
                    headers = mapOf("Location" to next)
                )
            }
        }
        val creds = {
            AuthorizedCredentials(
                apiBaseUrl = "https://api.example.com",
                apiKey = "k"
            )
        }
        val loopResult = CrestNetwork(loopTransport, credentialsProvider = creds)
            .fetchHtml("https://api.example.com/a")
        assertTrue(loopResult is CrestFetchResult.Failure)
        assertTrue((loopResult as CrestFetchResult.Failure).diagnostic.message.contains("loop", ignoreCase = true))

        var hop = 0
        val chainTransport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                hop++
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 302,
                    headers = mapOf("Location" to "/hop-$hop")
                )
            }
        }
        val chainResult = CrestNetwork(chainTransport, credentialsProvider = creds)
            .fetchHtml("https://api.example.com/hop-0")
        assertTrue(chainResult is CrestFetchResult.Failure)
        assertTrue((chainResult as CrestFetchResult.Failure).diagnostic.message.contains("Too many redirects"))
    }

    @Test
    fun redirects_rejectsUnsafeAndMissingLocation() = runBlocking {
        val creds = {
            AuthorizedCredentials(
                apiBaseUrl = "https://api.example.com",
                apiKey = "k"
            )
        }

        val unsafeTransport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 302,
                    headers = mapOf("Location" to "javascript:alert(1)")
                )
            }
        }
        val unsafeResult = CrestNetwork(unsafeTransport, credentialsProvider = creds)
            .fetchHtml("https://api.example.com/start")
        assertTrue(unsafeResult is CrestFetchResult.Failure)
        assertEquals(AccessStatus.INVALID_URL, (unsafeResult as CrestFetchResult.Failure).diagnostic.status)

        val missingLocationTransport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 302,
                    headers = emptyMap()
                )
            }
        }
        val missingResult = CrestNetwork(missingLocationTransport, credentialsProvider = creds)
            .fetchHtml("https://api.example.com/start")
        assertTrue(missingResult is CrestFetchResult.Failure)
        assertEquals(AccessStatus.HTTP_ERROR, (missingResult as CrestFetchResult.Failure).diagnostic.status)
    }

    @Test
    fun htmlRequest_keepsAutomaticRedirectsEnabled() = runBlocking {
        var sawAllowRedirects: Boolean? = null
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                sawAllowRedirects = allowRedirects
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 200,
                    contentType = "text/html",
                    body = "<html><body>ok</body></html>"
                )
            }
        }
        val result = CrestNetwork(transport).fetchHtml("$baseUrl/")
        assertTrue(result is CrestFetchResult.Success)
        assertEquals(true, sawAllowRedirects)
    }
}
