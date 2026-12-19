package com.crest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrestSettingsStatusTest {
    private class FakeStore : CrestKeyValueStore {
        val data = mutableMapOf<String, String>()
        override fun getString(key: String): String? = data[key]
        override fun putString(key: String, value: String) {
            data[key] = value
        }
        override fun clear() {
            data.clear()
        }
    }

    private val dayMillis = 24L * 60L * 60L * 1000L

    @Test
    fun htmlSourceBadgesAndSummariesAreHonest() {
        assertEquals(
            CrestStatusBadge("Unknown", CrestBadgeTone.NEUTRAL),
            CrestSettingsStatus.htmlSourceBadge(null)
        )
        assertEquals(
            CrestStatusBadge("Connected", CrestBadgeTone.SUCCESS),
            CrestSettingsStatus.htmlSourceBadge(AccessStatus.OK_HTML)
        )
        assertEquals(
            CrestStatusBadge("Verification required", CrestBadgeTone.ERROR),
            CrestSettingsStatus.htmlSourceBadge(AccessStatus.CHALLENGE_PAGE)
        )
        for (blocked in listOf(
            AccessStatus.HTTP_FORBIDDEN,
            AccessStatus.HTTP_RATE_LIMITED,
            AccessStatus.HTTP_SERVICE_UNAVAILABLE,
            AccessStatus.HTTP_ERROR,
            AccessStatus.EMPTY_RESPONSE
        )) {
            assertEquals(
                CrestStatusBadge("HTTP blocked", CrestBadgeTone.ERROR),
                CrestSettingsStatus.htmlSourceBadge(blocked)
            )
        }
        assertEquals(
            CrestStatusBadge("Unknown", CrestBadgeTone.WARNING),
            CrestSettingsStatus.htmlSourceBadge(AccessStatus.NETWORK_ERROR)
        )
        assertEquals(
            CrestStatusBadge("Invalid URL", CrestBadgeTone.ERROR),
            CrestSettingsStatus.htmlSourceBadge(AccessStatus.INVALID_URL)
        )

        assertTrue(
            CrestSettingsStatus.htmlSourceSummary(null).contains("No connection test", ignoreCase = true)
        )
        assertTrue(
            CrestSettingsStatus.htmlSourceSummary(AccessStatus.CHALLENGE_PAGE)
                .contains("Cloudflare", ignoreCase = true)
        )
        assertTrue(
            CrestSettingsStatus.htmlSourceSummary(AccessStatus.PARSING_ERROR)
                .contains("structure was missing", ignoreCase = true)
        )
        // None of the honest summaries claims a blocked challenge is solved.
        assertFalse(
            CrestSettingsStatus.htmlSourceSummary(AccessStatus.CHALLENGE_PAGE)
                .contains("bypass", ignoreCase = true)
        )
    }

    @Test
    fun snapshotAndBrowserBadgesReflectActualAvailability() {
        assertEquals(
            CrestStatusBadge("Not configured", CrestBadgeTone.NEUTRAL),
            CrestSettingsStatus.snapshotBadge(0)
        )
        assertEquals(
            CrestStatusBadge("Imported snapshot available", CrestBadgeTone.SUCCESS),
            CrestSettingsStatus.snapshotBadge(1)
        )
        assertEquals(
            CrestStatusBadge("Imported snapshot available", CrestBadgeTone.SUCCESS),
            CrestSettingsStatus.snapshotBadge(ImportedPagesStore.MAX_SNAPSHOTS)
        )
        assertEquals(
            CrestStatusBadge("Browser ready", CrestBadgeTone.SUCCESS),
            CrestSettingsStatus.browserBadge(true)
        )
        assertEquals(
            CrestStatusBadge("Browser unavailable", CrestBadgeTone.ERROR),
            CrestSettingsStatus.browserBadge(false)
        )
        assertEquals(10, CrestSettingsStatus.EXTENSION_VERSION)
        assertEquals("UncutMaza", CrestSettingsStatus.WEBSITE_NAME)
        assertEquals("https://uncutmaza.cc/", CrestSettingsStatus.WEBSITE_URL)
        assertTrue(CrestSettingsStatus.BROWSER_NOTE.contains("24 hours"))
        assertTrue(CrestSettingsStatus.BROWSER_NOTE.contains("never reads or copies browser cookies"))
    }

    @Test
    fun apiConfigurationIsNeverReportedAsConnected() {
        assertEquals(
            CrestStatusBadge("Not configured", CrestBadgeTone.NEUTRAL),
            CrestSettingsStatus.apiConfigurationBadge(AuthorizedCredentials())
        )
        // Even if a connection test succeeded, a saved base URL is only "Configured" (amber)
        // because endpoint paths/schema are not implemented.
        val configured = AuthorizedCredentials(apiBaseUrl = "https://api.example.com")
        assertEquals(
            CrestStatusBadge("Configured", CrestBadgeTone.WARNING),
            CrestSettingsStatus.apiConfigurationBadge(configured)
        )

        val overview = CrestSettingsStatus.overview(
            credentials = configured,
            lastStatus = AccessStatus.OK_HTML,
            lastStatusText = "OK",
            snapshotCount = 2
        )
        assertEquals("Connected", overview.htmlSource.label)
        assertEquals("Configured", overview.authorizedApi.label)
        assertEquals(CrestBadgeTone.WARNING, overview.authorizedApi.tone)
        assertEquals(DataSourceMode.AUTHORIZED_API_UNCONFIGURED.displayName, overview.activeModeLabel)
        assertEquals("https://api.example.com", overview.activeModeTarget)
        assertTrue(overview.apiSummary.contains("not implemented", ignoreCase = true))
        assertTrue(overview.snapshotSummary.contains("2 of 8"))
        assertNull(overview.challengeMessage)
        assertNull(overview.recentError)
    }

    @Test
    fun cloudflareChallengeUsesExactMessageAndNeverClaimsSuccess() {
        val creds = AuthorizedCredentials()
        val overview = CrestSettingsStatus.overview(
            credentials = creds,
            lastStatus = AccessStatus.CHALLENGE_PAGE,
            lastStatusText = "Cloudflare challenge page detected (HTTP 403).",
            snapshotCount = 1
        )
        assertEquals(CrestBadgeTone.ERROR, overview.htmlSource.tone)
        assertEquals("Verification required", overview.htmlSource.label)
        assertEquals(
            "The website returned a Cloudflare security challenge to Crest's normal HTTP request.",
            overview.challengeMessage
        )
        assertEquals(
            "The website returned a Cloudflare security challenge to Crest's normal HTTP request.",
            CrestSettingsStatus.CLOUDFLARE_CHALLENGE_MESSAGE
        )
        // Challenge has its own dedicated message; the generic error banner stays hidden.
        assertNull(overview.recentError)
        // Snapshot availability is independent and can still be green.
        assertEquals(CrestBadgeTone.SUCCESS, overview.importedSnapshots.tone)
        assertEquals("Original HTML Source", overview.activeModeLabel)
        assertEquals("https://uncutmaza.cc", overview.activeModeTarget)
        assertTrue(overview.htmlSourceSummary.contains("Manual website browsing is separate"))
    }

    @Test
    fun nonChallengeErrorsAreSanitizedAndRedacted() {
        val raw = "HTTP 403 Forbidden\nAuthorization: Bearer supersecretkey123\n" +
            "Request URL: https://uncutmaza.cc/?token=hiddenvalue&s=avatar"
        val overview = CrestSettingsStatus.overview(
            credentials = AuthorizedCredentials(),
            lastStatus = AccessStatus.HTTP_FORBIDDEN,
            lastStatusText = raw,
            snapshotCount = 0
        )
        assertEquals("HTTP blocked", overview.htmlSource.label)
        val error = overview.recentError
        assertNotNull(error)
        assertFalse(error!!.contains("supersecretkey123"))
        assertFalse(error.contains("hiddenvalue"))
        assertTrue(error.contains("[REDACTED]"))
        assertNull(overview.challengeMessage)
    }

    @Test
    fun sanitizeErrorTextHandlesBlankPlaceholdersAndBoundsLength() {
        assertNull(CrestSettingsStatus.sanitizeErrorText(null))
        assertNull(CrestSettingsStatus.sanitizeErrorText("   "))
        assertNull(CrestSettingsStatus.sanitizeErrorText("Not tested yet."))
        assertEquals("plain error", CrestSettingsStatus.sanitizeErrorText("  plain error  "))
        val longText = "x".repeat(2000)
        val bounded = CrestSettingsStatus.sanitizeErrorText(longText)
        assertNotNull(bounded)
        assertTrue(bounded!!.length <= 600)
        assertTrue(bounded.endsWith("…"))
    }

    @Test
    fun snapshotExpiryLabelsCoverBoundaryCases() {
        val importedAt = 1_000_000L
        assertEquals("Expired", CrestSettingsStatus.remainingExpiryLabel(importedAt, importedAt + dayMillis))
        assertEquals(
            "Expired",
            CrestSettingsStatus.remainingExpiryLabel(importedAt, importedAt + dayMillis + 1L)
        )
        assertEquals(
            "Expires in 23h 59m",
            CrestSettingsStatus.remainingExpiryLabel(importedAt, importedAt + 1_000L)
        )
        assertEquals(
            "Expires in 1h 0m",
            CrestSettingsStatus.remainingExpiryLabel(importedAt, importedAt + dayMillis - 3_600_000L)
        )
        assertEquals(
            "Expires in 5m",
            CrestSettingsStatus.remainingExpiryLabel(importedAt, importedAt + dayMillis - 300_000L)
        )
        assertEquals(
            "Expires in under a minute",
            CrestSettingsStatus.remainingExpiryLabel(importedAt, importedAt + dayMillis - 10_000L)
        )
    }

    @Test
    fun technicalDetailsIncludeSnapshotInfoButNeverHtmlOrSecrets() {
        val summary = ImportedPageSummary(
            url = "https://uncutmaza.cc/movie/sample?token=securesecret",
            importedAtMillis = 10_000L,
            pageType = ImportedPageType.DETAIL,
            htmlChars = 123_456,
            title = "Sample Movie",
            cardCount = 0
        )
        val details = CrestSettingsStatus.snapshotTechnicalDetails(summary, nowMillis = 70_000L)
        assertTrue(details.contains("https://uncutmaza.cc/movie/sample?token=[REDACTED]"))
        assertFalse(details.contains("securesecret"))
        assertTrue(details.contains("Title: Sample Movie"))
        assertTrue(details.contains("Page type: Detail page"))
        assertTrue(details.contains("Video cards: 0"))
        assertTrue(details.contains("HTML size: 123456 chars"))
        assertTrue(details.contains("not displayed or logged"))
        assertTrue(details.contains("Expiry: Expires in 23h 59m"))
        assertFalse(details.contains("<html"))
        assertFalse(details.contains("<body"))

        assertEquals(
            "Imported snapshot: (none)",
            CrestSettingsStatus.snapshotTechnicalDetails(null, 0L)
        )

        val line = CrestSettingsStatus.summaryLine(summary, nowMillis = 70_000L)
        assertTrue(line.contains("Sample Movie — Detail page · 0 video cards"))
        assertTrue(line.contains("https://uncutmaza.cc/movie/sample?token=[REDACTED]"))
        assertFalse(line.contains("securesecret"))
        assertEquals("2 of 8", CrestSettingsStatus.formatCount(2, 8))
    }

    @Test
    fun settingsPersistClassificationAndClearCredentialsSeparately() {
        val store = FakeStore()
        CrestSettings.initForTest(store)
        try {
            assertNull(CrestSettings.getLastClassification())
            assertNull(CrestSettings.saveCredentials("https://api.example.com", "key123", "tok123"))
            val diagnostic = DiagnosticResult(
                status = AccessStatus.CHALLENGE_PAGE,
                httpCode = 403,
                message = "Cloudflare challenge page detected (HTTP 403).",
                detail = "Not bypassed.",
                url = "https://uncutmaza.cc/",
                traffic = TrafficDiagnostic(
                    method = "GET",
                    requestUrl = "https://uncutmaza.cc/",
                    statusCode = 403,
                    cfMitigated = "challenge",
                    classification = AccessStatus.CHALLENGE_PAGE
                )
            )
            CrestSettings.setLastStatus(diagnostic)
            assertEquals(AccessStatus.CHALLENGE_PAGE, CrestSettings.getLastClassification())
            assertTrue(CrestSettings.getLastTraffic()!!.contains("Classification: CHALLENGE_PAGE"))
            assertTrue(CrestSettings.getLastTraffic()!!.contains("CF-Mitigated: challenge"))

            // Clearing API configuration leaves diagnostics/classification intact.
            CrestSettings.clearCredentials()
            assertNull(CrestSettings.readCredentials().apiBaseUrl)
            assertNull(CrestSettings.readCredentials().apiKey)
            assertNull(CrestSettings.readCredentials().bearerToken)
            assertEquals(AccessStatus.CHALLENGE_PAGE, CrestSettings.getLastClassification())
            assertTrue(CrestSettings.getLastStatus().contains("Cloudflare challenge"))
            assertNotNull(CrestSettings.getLastTraffic())

            // Full reset also clears status, traffic, and classification.
            CrestSettings.clear()
            assertNull(CrestSettings.getLastClassification())
            assertNull(CrestSettings.getLastTraffic())
            assertEquals("Not tested yet.", CrestSettings.getLastStatus())
        } finally {
            CrestSettings.initForTest(FakeStore())
        }
    }
}
