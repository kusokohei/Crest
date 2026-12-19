package com.crest

import kotlinx.coroutines.CancellationException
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
        val detailDiagnostic = (detail as CrestSourceResult.Failure).diagnostic
        assertEquals(AccessStatus.PARSING_ERROR, detailDiagnostic.status)
        assertTrue(detailDiagnostic.message.contains("parsing", ignoreCase = true))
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

    @Test
    fun redactSecrets_removesUrlUserInfoAndExtendedSecretQueryParams() {
        val input = "https://user:pass@api.example.com/v1?api-key=k1&refresh_token=r1" +
            "&session_id=s1&cf_clearance=c1&__cf_bm=b1&page=2"
        val redacted = CrestAccessDiagnostics.redactSecrets(input)

        assertFalse(redacted.contains("user:pass"))
        assertFalse(redacted.contains("k1"))
        assertFalse(redacted.contains("r1"))
        assertFalse(redacted.contains("s1"))
        assertFalse(redacted.contains("c1"))
        assertFalse(redacted.contains("b1"))
        assertTrue(redacted.contains("https://[REDACTED]@api.example.com"))
        assertTrue(redacted.contains("page=2"))
    }

    @Test
    fun trafficDiagnostic_containsOnlyAllowListedSanitizedFields() = runBlocking {
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                return HttpResponseSnapshot(
                    url = "https://user:pass@uncutmaza.cc/final?session=sesssecret&page=3",
                    statusCode = 403,
                    contentType = "text/html; charset=UTF-8",
                    body = "<html><body>challenge</body></html>",
                    headers = mapOf(
                        "Server" to "cloudflare",
                        "CF-Mitigated" to "challenge",
                        "CF-Ray" to "abc123-LAX",
                        "Set-Cookie" to "cf_clearance=cookievalue; Path=/",
                        "Cookie" to "session=cookiecookie",
                        "Authorization" to "Bearer authorsecret",
                        "X-API-Key" to "apisecret"
                    )
                )
            }
        }

        val result = CrestNetwork(transport)
            .fetchHtml("$baseUrl/?api_key=topsecret&token=toksecret")
        assertTrue(result is CrestFetchResult.Failure)
        val diagnostic = (result as CrestFetchResult.Failure).diagnostic
        assertEquals(AccessStatus.CHALLENGE_PAGE, diagnostic.status)
        val traffic = diagnostic.traffic
        assertTrue(traffic != null)
        val formatted = traffic!!.format()

        assertEquals("GET", traffic.method)
        assertEquals(403, traffic.statusCode)
        assertEquals("text/html; charset=UTF-8", traffic.contentType)
        assertEquals("cloudflare", traffic.server)
        assertEquals("challenge", traffic.cfMitigated)
        assertEquals("abc123-LAX", traffic.cfRay)
        assertEquals(AccessStatus.CHALLENGE_PAGE, traffic.classification)
        assertTrue(formatted.contains("Method: GET"))
        assertTrue(formatted.contains("HTTP Status: 403"))
        assertTrue(formatted.contains("Classification: CHALLENGE_PAGE"))
        assertTrue(formatted.contains("CF-Mitigated: challenge"))
        assertTrue(formatted.contains("CF-Ray: abc123-LAX"))

        assertFalse(formatted.contains("topsecret"))
        assertFalse(formatted.contains("toksecret"))
        assertFalse(formatted.contains("sesssecret"))
        assertFalse(formatted.contains("user:pass"))
        assertFalse(formatted.contains("cookievalue"))
        assertFalse(formatted.contains("cookiecookie"))
        assertFalse(formatted.contains("authorsecret"))
        assertFalse(formatted.contains("apisecret"))
        assertFalse(formatted.contains("Set-Cookie", ignoreCase = true))
        assertFalse(formatted.contains("Authorization", ignoreCase = true))
        assertFalse(formatted.contains("cf_clearance"))
    }

    @Test
    fun trafficDiagnostic_recordsRedactedManualRedirectHopsForCredentialedRequests() = runBlocking {
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                return if (url.startsWith("https://api.example.com/start")) {
                    HttpResponseSnapshot(
                        url = url,
                        statusCode = 302,
                        headers = mapOf(
                            "Location" to "/v2/final?session=sesssecret&cf_clearance=clearsecret"
                        )
                    )
                } else {
                    HttpResponseSnapshot(
                        url = url,
                        statusCode = 200,
                        contentType = "text/html",
                        body = "<html><body>ok</body></html>",
                        headers = mapOf("Server" to "origin")
                    )
                }
            }
        }

        val network = CrestNetwork(
            transport = transport,
            credentialsProvider = {
                AuthorizedCredentials(
                    apiBaseUrl = "https://api.example.com",
                    apiKey = "secret-api-key"
                )
            }
        )

        val result = network.fetchHtml("https://api.example.com/start?token=hopsecret")
        assertTrue(result is CrestFetchResult.Success)
        val traffic = (result as CrestFetchResult.Success).diagnostic.traffic
        assertTrue(traffic != null)
        assertEquals(1, traffic!!.redirects.size)
        val hop = traffic.redirects.first()
        assertEquals(302, hop.statusCode)
        assertFalse(hop.fromUrl.contains("hopsecret"))
        assertFalse(hop.toUrl.contains("sesssecret"))
        assertFalse(hop.toUrl.contains("clearsecret"))
        assertTrue(hop.toUrl.contains("https://api.example.com/v2/final"))

        val formatted = traffic.format()
        assertTrue(formatted.contains("Redirects:"))
        assertTrue(formatted.contains("302:"))
        assertTrue(formatted.contains("Classification: OK_HTML"))
        assertFalse(formatted.contains("hopsecret"))
        assertFalse(formatted.contains("sesssecret"))
        assertFalse(formatted.contains("clearsecret"))
        assertFalse(formatted.contains("secret-api-key"))
    }

    @Test
    fun trafficDiagnostic_networkExceptionIsSanitizedAndClassified() = runBlocking {
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                throw IOException("Connection reset with Authorization: Bearer exsecret")
            }
        }

        val result = CrestNetwork(transport)
            .fetchHtml("$baseUrl/?token=urlsecret&api_key=keysecret")
        assertTrue(result is CrestFetchResult.Failure)
        val diagnostic = (result as CrestFetchResult.Failure).diagnostic
        assertEquals(AccessStatus.NETWORK_ERROR, diagnostic.status)
        val traffic = diagnostic.traffic
        assertTrue(traffic != null)
        assertEquals(AccessStatus.NETWORK_ERROR, traffic!!.classification)
        assertNull(traffic.statusCode)
        val formatted = traffic.format()
        assertTrue(formatted.contains("HTTP Status: (no response)"))
        assertFalse(formatted.contains("urlsecret"))
        assertFalse(formatted.contains("keysecret"))
        assertFalse(formatted.contains("exsecret"))
    }

    @Test
    fun settings_storesOnlyLatestTrafficAndClearsIt() {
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

        val first = TrafficDiagnostic(
            method = "GET",
            requestUrl = "https://uncutmaza.cc/first",
            statusCode = 403,
            classification = AccessStatus.CHALLENGE_PAGE
        )
        CrestSettings.setLastStatus(
            DiagnosticResult(
                status = AccessStatus.CHALLENGE_PAGE,
                httpCode = 403,
                message = "Challenge",
                traffic = first
            )
        )
        assertTrue(CrestSettings.getLastTraffic()!!.contains("/first"))

        val second = TrafficDiagnostic(
            method = "GET",
            requestUrl = "https://uncutmaza.cc/second",
            statusCode = 200,
            classification = AccessStatus.OK_HTML
        )
        CrestSettings.setLastStatus(
            DiagnosticResult(
                status = AccessStatus.OK_HTML,
                httpCode = 200,
                message = "OK",
                traffic = second
            )
        )
        val latest = CrestSettings.getLastTraffic()
        assertTrue(latest!!.contains("/second"))
        assertFalse(latest.contains("/first"))

        CrestSettings.clear()
        assertNull(CrestSettings.getLastTraffic())
        assertEquals("Not tested yet.", CrestSettings.getLastStatus())
    }

    @Test
    fun apiCredentials_areNeverAttachedToHttpOrInvalidApiBaseUrls() = runBlocking {
        val capturedHeaders = mutableListOf<Map<String, String>>()
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                capturedHeaders.add(headers)
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 200,
                    contentType = "text/html",
                    body = "<html><body>ok</body></html>"
                )
            }
        }

        val httpNetwork = CrestNetwork(
            transport = transport,
            credentialsProvider = {
                AuthorizedCredentials(
                    apiBaseUrl = "http://api.example.com",
                    apiKey = "secret-key",
                    bearerToken = "secret-token"
                )
            }
        )
        httpNetwork.fetchHtml("http://api.example.com/v1/catalog")
        assertNull(capturedHeaders.last()["X-API-Key"])
        assertNull(capturedHeaders.last()["Authorization"])

        val userInfoNetwork = CrestNetwork(
            transport = transport,
            credentialsProvider = {
                AuthorizedCredentials(
                    apiBaseUrl = "https://user:pass@api.example.com",
                    apiKey = "secret-key",
                    bearerToken = "secret-token"
                )
            }
        )
        userInfoNetwork.fetchHtml("https://user:pass@api.example.com/v1/catalog")
        assertNull(capturedHeaders.last()["X-API-Key"])
        assertNull(capturedHeaders.last()["Authorization"])
    }

    @Test
    fun settings_rejectsNonHttpsAndUserInfoApiBaseUrls() {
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

        val plainHttpError = CrestSettings.saveCredentials(
            apiBaseUrl = "http://api.example.com",
            apiKey = "key123",
            bearerToken = null
        )
        assertTrue(plainHttpError != null)
        assertNull(CrestSettings.readCredentials().apiBaseUrl)

        val userInfoError = CrestSettings.saveCredentials(
            apiBaseUrl = "https://user:pass@api.example.com",
            apiKey = "key123",
            bearerToken = null
        )
        assertTrue(userInfoError != null)
        assertNull(CrestSettings.readCredentials().apiBaseUrl)

        val ok = CrestSettings.saveCredentials(
            apiBaseUrl = "https://api.example.com",
            apiKey = "key123",
            bearerToken = "tok123"
        )
        assertNull(ok)
        assertEquals("https://api.example.com", CrestSettings.readCredentials().apiBaseUrl)
    }

    @Test
    fun networkFetchHtml_propagatesCancellationException() = runBlocking {
        val transport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                throw CancellationException("cancelled by caller")
            }
        }

        var caught: CancellationException? = null
        try {
            CrestNetwork(transport).fetchHtml("$baseUrl/")
        } catch (e: CancellationException) {
            caught = e
        }
        assertTrue("CancellationException must not be converted into a failure result", caught != null)
        assertEquals("cancelled by caller", caught?.message)
    }

    @Test
    fun dataSource_distinguishesNetworkChallengeFromParsingFailure() = runBlocking {
        val challengeTransport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 403,
                    contentType = "text/html",
                    body = "<html><body>blocked</body></html>",
                    headers = mapOf("CF-Mitigated" to "challenge")
                )
            }
        }
        val challengeSource = HtmlCrestDataSource(CrestNetwork(challengeTransport), baseUrl)
        val challenge = challengeSource.fetchHomepage(1)
        assertTrue(challenge is CrestSourceResult.Failure)
        assertEquals(AccessStatus.CHALLENGE_PAGE, (challenge as CrestSourceResult.Failure).diagnostic.status)

        val parsingTransport = object : CrestHttpTransport {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSeconds: Int,
                allowRedirects: Boolean
            ): HttpResponseSnapshot {
                return HttpResponseSnapshot(
                    url = url,
                    statusCode = 200,
                    contentType = "text/html",
                    body = "<html><body><p>No title metadata</p></body></html>"
                )
            }
        }
        val parsingSource = HtmlCrestDataSource(CrestNetwork(parsingTransport), baseUrl)
        val parsing = parsingSource.fetchDetail("$baseUrl/item")
        assertTrue(parsing is CrestSourceResult.Failure)
        assertEquals(AccessStatus.PARSING_ERROR, (parsing as CrestSourceResult.Failure).diagnostic.status)
    }
}
