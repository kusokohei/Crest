package com.crest

import java.util.Locale

/** Visual tone for a small status badge in the Settings sheet. */
enum class CrestBadgeTone { SUCCESS, WARNING, ERROR, INFO, NEUTRAL }

data class CrestStatusBadge(
    val label: String,
    val tone: CrestBadgeTone
)

/**
 * Pure status model for the Settings screen. Kept free of Android imports so the
 * "honest status" rules can be unit-tested deterministically.
 */
data class CrestConnectionOverview(
    val htmlSource: CrestStatusBadge,
    val importedSnapshots: CrestStatusBadge,
    val authorizedApi: CrestStatusBadge,
    val activeModeLabel: String,
    val activeModeTarget: String,
    val htmlSourceSummary: String,
    val snapshotSummary: String,
    val apiSummary: String,
    val challengeMessage: String?,
    val recentError: String?
)

object CrestSettingsStatus {
    const val EXTENSION_VERSION = 10
    const val WEBSITE_NAME = "UncutMaza"
    const val WEBSITE_URL = "https://uncutmaza.cc/"
    const val CLOUDFLARE_CHALLENGE_MESSAGE =
        "The website returned a Cloudflare security challenge to Crest's normal HTTP request."
    const val BROWSER_NOTE =
        "Manual browsing only. Crest never reads or copies browser cookies. Snapshots are used " +
            "only for the exact imported URL, expire after 24 hours, and at most " +
            "${ImportedPagesStore.MAX_SNAPSHOTS} are kept."
    const val HOMEPAGE_MISSING_INSTRUCTION = CrestHomepage.HOMEPAGE_MISSING_MESSAGE
    const val DETAIL_PAGE_HOMEPAGE_WARNING =
        "Your last imported page is a video detail page. Crest still needs the homepage listing to populate Latest Videos."
    private const val NOT_TESTED = "Not tested yet."
    private const val MAX_ERROR_CHARS = 600
    private const val EXPIRATION_MILLIS = ImportedPagesStore.EXPIRATION_MILLIS

    fun htmlSourceBadge(lastStatus: AccessStatus?): CrestStatusBadge = when (lastStatus) {
        null -> CrestStatusBadge("Unknown", CrestBadgeTone.NEUTRAL)
        AccessStatus.OK_HTML -> CrestStatusBadge("Connected", CrestBadgeTone.SUCCESS)
        AccessStatus.CHALLENGE_PAGE -> CrestStatusBadge("Verification required", CrestBadgeTone.ERROR)
        AccessStatus.HTTP_FORBIDDEN,
        AccessStatus.HTTP_RATE_LIMITED,
        AccessStatus.HTTP_SERVICE_UNAVAILABLE,
        AccessStatus.HTTP_ERROR,
        AccessStatus.EMPTY_RESPONSE -> CrestStatusBadge("HTTP blocked", CrestBadgeTone.ERROR)
        AccessStatus.INVALID_URL -> CrestStatusBadge("Invalid URL", CrestBadgeTone.ERROR)
        AccessStatus.PARSING_ERROR,
        AccessStatus.UNEXPECTED_JSON,
        AccessStatus.NETWORK_TIMEOUT,
        AccessStatus.NETWORK_ERROR -> CrestStatusBadge("Unknown", CrestBadgeTone.WARNING)
        AccessStatus.SNAPSHOT_EXPIRED -> CrestStatusBadge("Snapshot expired", CrestBadgeTone.WARNING)
    }

    fun snapshotBadge(snapshotCount: Int): CrestStatusBadge {
        return if (snapshotCount > 0) {
            CrestStatusBadge("Imported snapshot available", CrestBadgeTone.SUCCESS)
        } else {
            CrestStatusBadge("Not configured", CrestBadgeTone.NEUTRAL)
        }
    }

    /**
     * API configuration status is intentionally about configuration only. A saved base URL
     * does not mean the API is connected: endpoint paths/schema are not implemented, so it is
     * shown as amber "Configured" rather than green "Connected".
     */
    fun apiConfigurationBadge(credentials: AuthorizedCredentials): CrestStatusBadge {
        return if (credentials.apiBaseUrl.isNullOrBlank()) {
            CrestStatusBadge("Not configured", CrestBadgeTone.NEUTRAL)
        } else {
            CrestStatusBadge("Configured", CrestBadgeTone.WARNING)
        }
    }

    fun browserBadge(available: Boolean): CrestStatusBadge {
        return if (available) {
            CrestStatusBadge("Browser ready", CrestBadgeTone.SUCCESS)
        } else {
            CrestStatusBadge("Browser unavailable", CrestBadgeTone.ERROR)
        }
    }

    fun htmlSourceSummary(status: AccessStatus?): String = when (status) {
        null -> "No connection test has been run yet."
        AccessStatus.OK_HTML -> "The last normal HTTP request returned usable HTML."
        AccessStatus.CHALLENGE_PAGE ->
            "Cloudflare challenged the last normal HTTP request. Manual website browsing is separate."
        AccessStatus.HTTP_FORBIDDEN,
        AccessStatus.HTTP_RATE_LIMITED,
        AccessStatus.HTTP_SERVICE_UNAVAILABLE,
        AccessStatus.HTTP_ERROR ->
            "The last normal HTTP request was blocked or failed before HTML was returned."
        AccessStatus.EMPTY_RESPONSE -> "The last response contained no usable HTML."
        AccessStatus.PARSING_ERROR -> "HTML was received, but the expected page structure was missing."
        AccessStatus.UNEXPECTED_JSON -> "The last response was not the expected HTML page."
        AccessStatus.NETWORK_TIMEOUT -> "The last request timed out."
        AccessStatus.NETWORK_ERROR -> "The last request failed with a network error."
        AccessStatus.INVALID_URL -> "The configured target URL was not a valid HTTPS URL."
        AccessStatus.SNAPSHOT_EXPIRED ->
            "The imported homepage snapshot expired and was not used. Re-import the homepage in the website browser."
    }

    /** True when a valid, unexpired homepage LISTING snapshot is currently stored. */
    fun homepageListingAvailable(snapshots: List<ImportedPageSummary>): Boolean {
        return snapshots.any {
            it.url == ImportedPagesStore.SITE_HOME_URL && it.pageType == ImportedPageType.LISTING
        }
    }

    /**
     * Warning shown in Website Browser when the latest import is a video detail page
     * and no homepage listing snapshot exists yet.
     */
    fun detailPageHomepageWarning(
        lastImported: ImportedPageSummary?,
        snapshots: List<ImportedPageSummary>
    ): String? {
        return if (lastImported?.pageType == ImportedPageType.DETAIL &&
            !homepageListingAvailable(snapshots)
        ) {
            DETAIL_PAGE_HOMEPAGE_WARNING
        } else {
            null
        }
    }

    fun overview(
        credentials: AuthorizedCredentials,
        lastStatus: AccessStatus?,
        lastStatusText: String?,
        snapshotCount: Int
    ): CrestConnectionOverview {
        val mode = CrestDataSourceSelector.resolveMode(credentials)
        val target = if (mode == DataSourceMode.ORIGINAL_HTML) {
            CrestProvider.DEFAULT_MAIN_URL
        } else {
            CrestAccessDiagnostics.redactSecrets(credentials.apiBaseUrl.orEmpty())
        }
        val snapshotSummary = if (snapshotCount > 0) {
            "$snapshotCount of ${ImportedPagesStore.MAX_SNAPSHOTS} snapshots stored. " +
                "Used only for their exact imported page URLs."
        } else {
            "No imported page snapshots are stored yet."
        }
        val apiSummary = if (credentials.apiBaseUrl.isNullOrBlank()) {
            "No API base URL saved. Original HTML source is active."
        } else {
            "Base URL saved at ${CrestAccessDiagnostics.redactSecrets(credentials.apiBaseUrl)}. " +
                "API endpoint paths and schema are not implemented yet."
        }
        val challenge = if (lastStatus == AccessStatus.CHALLENGE_PAGE) {
            CLOUDFLARE_CHALLENGE_MESSAGE
        } else {
            null
        }
        val recentError = if (lastStatus == null || lastStatus == AccessStatus.OK_HTML ||
            lastStatus == AccessStatus.CHALLENGE_PAGE
        ) {
            null
        } else {
            sanitizeErrorText(lastStatusText)
        }
        return CrestConnectionOverview(
            htmlSource = htmlSourceBadge(lastStatus),
            importedSnapshots = snapshotBadge(snapshotCount),
            authorizedApi = apiConfigurationBadge(credentials),
            activeModeLabel = mode.displayName,
            activeModeTarget = target,
            htmlSourceSummary = htmlSourceSummary(lastStatus),
            snapshotSummary = snapshotSummary,
            apiSummary = apiSummary,
            challengeMessage = challenge,
            recentError = recentError
        )
    }

    /** Returns a redacted, bounded error summary, or null for blank/"Not tested yet." text. */
    fun sanitizeErrorText(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals(NOT_TESTED, ignoreCase = true)) return null
        val safe = CrestAccessDiagnostics.redactSecrets(trimmed)
        return if (safe.length > MAX_ERROR_CHARS) safe.take(MAX_ERROR_CHARS - 1) + "…" else safe
    }

    /** Short remaining-lifetime description for a snapshot, e.g. "Expires in 23h 45m". */
    fun remainingExpiryLabel(importedAtMillis: Long, nowMillis: Long): String {
        val remaining = importedAtMillis + EXPIRATION_MILLIS - nowMillis
        if (remaining <= 0L) return "Expired"
        val minutes = remaining / 60_000L
        if (minutes < 1L) return "Expires in under a minute"
        val hours = minutes / 60L
        val minutesPart = minutes % 60L
        return if (hours > 0L) {
            "Expires in ${hours}h ${minutesPart}m"
        } else {
            "Expires in ${minutesPart}m"
        }
    }

    /** Sanitized technical-details block for the latest imported snapshot (never includes HTML). */
    fun snapshotTechnicalDetails(summary: ImportedPageSummary?, nowMillis: Long): String {
        if (summary == null) return "Imported snapshot: (none)"
        return buildString {
            append("Imported snapshot:\n")
            append("  URL: ").append(CrestAccessDiagnostics.redactSecrets(summary.url)).append('\n')
            append("  Title: ")
                .append(CrestAccessDiagnostics.redactSecrets(summary.title.ifBlank { "(untitled)" }))
                .append('\n')
            append("  Page type: ").append(summary.pageType?.displayName ?: "Unidentified page").append('\n')
            append("  Video cards: ").append(summary.cardCount).append('\n')
            append("  Imported: ").append(ImportedPagesStore.formatTimestamp(summary.importedAtMillis)).append('\n')
            append("  Expiry: ").append(remainingExpiryLabel(summary.importedAtMillis, nowMillis))
                .append(" (24h after import)\n")
            append("  HTML size: ").append(summary.htmlChars)
                .append(" chars (snapshot HTML is not displayed or logged)")
        }
    }

    /** Summary line for the saved-page list dialog. Never includes HTML. */
    fun summaryLine(summary: ImportedPageSummary, nowMillis: Long): String = buildString {
        append(summary.title.ifBlank { "(untitled)" })
        append(" — ").append(summary.pageType?.displayName ?: "Unidentified page")
        append(" · ").append(summary.cardCount).append(" video cards")
        append(" · ").append(ImportedPagesStore.formatTimestamp(summary.importedAtMillis))
        append(" · ").append(remainingExpiryLabel(summary.importedAtMillis, nowMillis))
        append("\n").append(CrestAccessDiagnostics.redactSecrets(summary.url))
    }

    fun formatCount(count: Int, max: Int): String =
        String.format(Locale.US, "%d of %d", count, max)
}
