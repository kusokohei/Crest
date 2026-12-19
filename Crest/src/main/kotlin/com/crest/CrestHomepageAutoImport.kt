package com.crest

import org.jsoup.Jsoup
import java.util.Locale

/**
 * UI/business states for automatic root-homepage detection. Kept Android-free so the
 * transition rules and exact user-facing labels are unit-testable.
 */
enum class HomepageAutoImportState(val displayName: String) {
    WAITING_FOR_WEBSITE("Waiting for website"),
    VERIFICATION_REQUIRED("Verification required"),
    WEBSITE_BROWSING("Website browsing"),
    HOMEPAGE_LISTING_DETECTED("Homepage listing detected"),
    IMPORTING_HOMEPAGE("Importing homepage"),
    HOMEPAGE_IMPORTED("Homepage imported"),
    NO_VIDEO_CARDS_DETECTED("No video cards detected"),
    IMPORT_FAILED("Import failed")
}

data class HomepageAutoImportDecision(
    val state: HomepageAutoImportState,
    val cardCount: Int? = null,
    val shouldCapture: Boolean = false
)

/**
 * Pure detector driven by lightweight [WebViewReadiness] observations. A listing is only
 * eligible for automatic capture after the same positive card count is seen in two
 * consecutive checks for the canonical root homepage, without a detail title or challenge
 * interstitial. It never reads HTML itself.
 */
class HomepageAutoImportDetector {
    private var previousCardCount: Int? = null

    fun reset() {
        previousCardCount = null
    }

    fun observe(snapshot: WebViewReadiness?): HomepageAutoImportDecision {
        if (snapshot == null) {
            reset()
            return HomepageAutoImportDecision(HomepageAutoImportState.WAITING_FOR_WEBSITE)
        }
        val rawUrl = snapshot.url.trim()
        if (rawUrl.isEmpty() || rawUrl == "about:blank") {
            reset()
            return HomepageAutoImportDecision(HomepageAutoImportState.WAITING_FOR_WEBSITE)
        }
        val canonical = ImportedPagesStore.canonicalize(rawUrl)
        if (canonical == null) {
            reset()
            return HomepageAutoImportDecision(HomepageAutoImportState.WEBSITE_BROWSING)
        }
        if (CrestHomepageAutoImport.looksLikeChallenge(snapshot)) {
            reset()
            return HomepageAutoImportDecision(HomepageAutoImportState.VERIFICATION_REQUIRED)
        }
        // Automatic import applies only to listing pages: the root homepage, registered
        // tag/category sections, and their `/page/N` pages. Search, detail, unregistered,
        // and foreign pages never qualify.
        if (!CrestHomepageAutoImport.isListingPageUrl(canonical)) {
            reset()
            return HomepageAutoImportDecision(HomepageAutoImportState.WEBSITE_BROWSING)
        }
        if (!snapshot.isComplete && !snapshot.isInteractive) {
            reset()
            return HomepageAutoImportDecision(HomepageAutoImportState.WAITING_FOR_WEBSITE)
        }
        // A detail page can contain recommendation cards; h1.entry-title always rejects it.
        if (snapshot.hasDetailTitle) {
            reset()
            return HomepageAutoImportDecision(HomepageAutoImportState.WEBSITE_BROWSING)
        }
        val cardCount = snapshot.effectiveCardCount
        val structuralOnly = snapshot.loopVideoCards <= 0 &&
            snapshot.cardCount <= 0 &&
            snapshot.linkedCardCandidates > 0
        if (cardCount <= 0 || (structuralOnly && !snapshot.listingHeading)) {
            reset()
            val state = if (snapshot.isComplete) {
                HomepageAutoImportState.NO_VIDEO_CARDS_DETECTED
            } else {
                HomepageAutoImportState.WAITING_FOR_WEBSITE
            }
            return HomepageAutoImportDecision(state)
        }

        val previous = previousCardCount
        if (previous != null && previous == cardCount) {
            // Consume the confirmation so a single stable listing cannot trigger repeated
            // captures unless another pair of checks confirms it again.
            previousCardCount = null
            return HomepageAutoImportDecision(
                state = HomepageAutoImportState.HOMEPAGE_LISTING_DETECTED,
                cardCount = cardCount,
                shouldCapture = true
            )
        }
        previousCardCount = cardCount
        return HomepageAutoImportDecision(
            state = HomepageAutoImportState.HOMEPAGE_LISTING_DETECTED,
            cardCount = cardCount,
            shouldCapture = false
        )
    }
}

sealed class HomepageCaptureCheck {
    data class Accepted(
        val url: String,
        val html: String,
        val title: String,
        val cardCount: Int,
        val contentHash: String
    ) : HomepageCaptureCheck()

    data class Rejected(
        val state: HomepageAutoImportState,
        val reason: String
    ) : HomepageCaptureCheck()
}

enum class HomepageRefreshOutcome {
    REFRESHED,
    SKIPPED_UNCHANGED,
    NOT_HOMEPAGE,
    UNAVAILABLE
}

/**
 * Pure rules for automatic homepage capture and CloudStream refresh decisions.
 */
object CrestHomepageAutoImport {
    const val SUCCESS_PREFIX = "Homepage imported —"
    const val REFRESH_FALLBACK_MESSAGE =
        "Homepage imported. Return to Crest and refresh Latest Videos."

    /**
     * Lightweight automatic-readiness script. It reports the same structural counters as
     * [CrestImportReadiness.READINESS_SCRIPT] plus a strong-interstitial challenge flag,
     * without serializing `outerHTML`, reading cookies, or accessing storage.
     */
    const val READINESS_SCRIPT =
        "(function(){try{" +
            "var d=document;" +
            "var t=d.body?(d.body.innerText||d.body.textContent||''):'';" +
            "var title=String(d.title||'');" +
            "var body=t.replace(/\\s+/g,' ');" +
            "var lt=title.toLowerCase();" +
            "var lb=body.toLowerCase();" +
            "var challenge=lt.indexOf('just a moment')>=0||lt.indexOf('attention required')>=0||" +
            "lb.indexOf('enable javascript and coo'+'kies to continue')>=0||" +
            "lb.indexOf('checking your browser before accessing')>=0||" +
            "!!d.querySelector('#challenge-form,#cf-challenge-running,#challenge-error-text,.cf-browser-verification');" +
            CrestImportReadiness.LISTING_CARD_JS +
            "return {" +
            "url:String(location.href||'')," +
            "title:title," +
            "readyState:String(d.readyState||'')," +
            "bodyTextLength:t.length," +
            "cardCount:d.querySelectorAll('a[data-title]').length," +
            "loopVideoCards:d.querySelectorAll('.videos-list article.loop-video').length," +
            "linkedCardCandidates:linkedCardCount(d)," +
            "listingHeading:hasListingHeading(d)," +
            "hasDetailTitle:!!d.querySelector('h1.entry-title')," +
            "videoCount:d.querySelectorAll('video').length," +
            "challengeDetected:challenge," +
            "bodyTextSample:body.slice(0,400)" +
            "};}catch(e){return null;}})()"

    /**
     * The single full-document capture probe is shared with the manual import path. It is
     * evaluated once only after the lightweight detector accepts a stable homepage.
     */
    const val CAPTURE_SCRIPT = CrestImportReadiness.PROBE_SCRIPT

    fun successMessage(cardCount: Int): String =
        "$SUCCESS_PREFIX $cardCount videos detected."

    fun statusText(
        state: HomepageAutoImportState,
        cardCount: Int? = null,
        detail: String? = null
    ): String {
        val extra = detail?.trim().orEmpty()
        return when (state) {
            HomepageAutoImportState.WAITING_FOR_WEBSITE ->
                if (extra.isEmpty()) "Waiting for website" else "Waiting for website — $extra"
            HomepageAutoImportState.VERIFICATION_REQUIRED ->
                if (extra.isEmpty()) {
                    "Verification required — complete the verification above manually. " +
                        "Crest does not bypass Cloudflare challenges."
                } else {
                    "Verification required — $extra"
                }
            HomepageAutoImportState.WEBSITE_BROWSING ->
                if (extra.isEmpty()) {
                    "Website browsing — open ${ImportedPagesStore.SITE_HOME_URL} to import the homepage listing."
                } else {
                    "Website browsing — $extra"
                }
            HomepageAutoImportState.HOMEPAGE_LISTING_DETECTED -> {
                if (extra.isNotEmpty()) {
                    "Homepage listing detected — $extra"
                } else if (cardCount != null) {
                    "Homepage listing detected — $cardCount video cards found. Confirming the listing is stable…"
                } else {
                    "Homepage listing detected"
                }
            }
            HomepageAutoImportState.IMPORTING_HOMEPAGE ->
                if (extra.isEmpty()) "Importing homepage…" else "Importing homepage — $extra"
            HomepageAutoImportState.HOMEPAGE_IMPORTED ->
                if (extra.isNotEmpty()) {
                    extra
                } else if (cardCount != null) {
                    successMessage(cardCount)
                } else {
                    "Homepage imported"
                }
            HomepageAutoImportState.NO_VIDEO_CARDS_DETECTED ->
                if (extra.isEmpty()) {
                    "No video cards detected — wait for the video listing to appear on " +
                        "${ImportedPagesStore.SITE_HOME_URL}."
                } else {
                    "No video cards detected — $extra"
                }
            HomepageAutoImportState.IMPORT_FAILED -> {
                if (extra.isEmpty()) {
                    "Import failed."
                } else if (extra.startsWith("Import failed", ignoreCase = true)) {
                    extra
                } else {
                    "Import failed: $extra"
                }
            }
        }
    }

    /**
     * True when [canonicalUrl] is an UncutMaza listing URL: the root homepage, a
     * registered tag/category section, or a `/page/{n}` page of either. Search queries,
     * detail pages, unregistered paths, and foreign URLs are rejected.
     */
    fun isListingPageUrl(canonicalUrl: String?): Boolean {
        return CrestHomepage.listingSectionPath(canonicalUrl) != null
    }

    /**
     * True for a stored, validated listing snapshot that CloudStream may refresh for:
     * the root homepage, a registered section, or a section/root `/page/N` page with
     * parsed cards. Detail, search, and cardless snapshots are never accepted.
     */
    fun isAcceptedHomepageSnapshot(snapshot: ImportedPageSnapshot): Boolean {
        return snapshot.pageType == ImportedPageType.LISTING &&
            snapshot.cardCount > 0 &&
            isListingPageUrl(snapshot.url)
    }

    fun looksLikeChallenge(snapshot: WebViewReadiness): Boolean {
        if (snapshot.challengeDetected) return true
        return looksLikeChallengeSignals(snapshot.title, snapshot.bodyTextSample)
    }

    fun looksLikeChallengeSignals(title: String?, bodyText: String?): Boolean {
        val lowerTitle = title.orEmpty().lowercase(Locale.US)
        if (lowerTitle.contains("just a moment") || lowerTitle.contains("attention required")) {
            return true
        }
        val lowerBody = bodyText.orEmpty().lowercase(Locale.US)
        return lowerBody.contains("enable javascript and cookies to continue") ||
            lowerBody.contains("checking your browser before accessing")
    }

    /**
     * Validates the one full HTML capture and computes the actual parsed card count. The
     * readiness card count is never trusted for the success message.
     */
    fun checkCapturedHomepage(probe: WebViewPageProbe?): HomepageCaptureCheck {
        if (probe == null) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.IMPORT_FAILED,
                "The homepage HTML could not be read (JavaScript returned no result)."
            )
        }
        val canonical = ImportedPagesStore.canonicalize(probe.url)
            ?: return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.IMPORT_FAILED,
                "The captured page is not an UncutMaza HTTPS page."
            )
        if (!probe.isComplete && !probe.readyState.equals("interactive", ignoreCase = true)) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.IMPORT_FAILED,
                "The homepage was still loading when it was captured."
            )
        }
        if (probe.html.isBlank() || ImportedPagesStore.isEmptyDocumentSkeleton(probe.html)) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.IMPORT_FAILED,
                "The captured homepage HTML was empty."
            )
        }
        if (probe.challengeDetected || looksLikeChallengeSignals(probe.title, probe.bodyTextSample)) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.VERIFICATION_REQUIRED,
                "complete the verification above manually."
            )
        }
        val document = Jsoup.parse(probe.html, canonical)
        if (CrestParser.looksLikeChallengePage(document)) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.VERIFICATION_REQUIRED,
                "complete the verification above manually."
            )
        }
        val detailHeading = document.selectFirst("h1.entry-title")
            ?.text()
            ?.trim()
            .orEmpty()
        if (probe.hasDetailTitle || detailHeading.isNotEmpty()) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.IMPORT_FAILED,
                "This is a video detail page (h1.entry-title), not the homepage listing."
            )
        }
        // Automatic capture only stores listing pages (root, registered sections, page/N).
        if (!isListingPageUrl(canonical)) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.IMPORT_FAILED,
                "The captured page is not an UncutMaza listing page."
            )
        }
        val detection = CrestListingCards.detect(document, canonical)
        if (detection.usedStructuralFallback && !CrestListingCards.hasListingHeading(document)) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.NO_VIDEO_CARDS_DETECTED,
                "no recognizable listing heading (such as \"Latest videos\") was found on " +
                    "$canonical."
            )
        }
        val parsed = detection.items
        val mapped = CrestHomepage.mapHomepageItems(parsed, canonical)
        if (parsed.isEmpty() || mapped.isEmpty()) {
            return HomepageCaptureCheck.Rejected(
                HomepageAutoImportState.NO_VIDEO_CARDS_DETECTED,
                "wait for the video listing to appear on $canonical. " +
                    "Candidate anchors found: ${detection.candidateAnchors}, candidate " +
                    "thumbnail links found: ${detection.candidateThumbnailLinks}, valid cards: " +
                    "${detection.validCardCount}." +
                    detection.reason.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
            )
        }
        val title = document.title().trim().take(300).ifEmpty { "Homepage" }
        return HomepageCaptureCheck.Accepted(
            url = canonical,
            html = probe.html,
            title = title,
            cardCount = parsed.size,
            contentHash = ImportedPagesStore.contentHash(probe.html)
        )
    }

    /**
     * Calls the host refresh API only after a changed, persisted root-homepage LISTING
     * snapshot. Unchanged snapshots never trigger a repeated refresh; an unavailable or
     * failing host API reports [HomepageRefreshOutcome.UNAVAILABLE] for the safe fallback.
     */
    fun refreshHomeAfterImport(
        snapshot: ImportedPageSnapshot,
        changed: Boolean,
        hostRefresh: () -> Boolean
    ): HomepageRefreshOutcome {
        if (!isAcceptedHomepageSnapshot(snapshot)) return HomepageRefreshOutcome.NOT_HOMEPAGE
        if (!changed) return HomepageRefreshOutcome.SKIPPED_UNCHANGED
        val refreshed = try {
            hostRefresh()
        } catch (_: Throwable) {
            false
        }
        return if (refreshed) {
            HomepageRefreshOutcome.REFRESHED
        } else {
            HomepageRefreshOutcome.UNAVAILABLE
        }
    }
}
