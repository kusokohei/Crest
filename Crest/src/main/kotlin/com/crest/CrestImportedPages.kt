package com.crest

import android.content.Context
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/**
 * Best-effort classification of an imported page snapshot. Null is used when the
 * page type cannot be reliably identified from its URL and confirmed selectors.
 */
enum class ImportedPageType(val displayName: String) {
    LISTING("Listing page"),
    SEARCH("Search results"),
    DETAIL("Detail page")
}

/**
 * A page snapshot captured only after an explicit "Import Current Page" action in
 * the visible browser. Contains no cookies, headers, or authentication tokens.
 */
data class ImportedPageSnapshot(
    val url: String,
    val html: String,
    val importedAtMillis: Long,
    val pageType: ImportedPageType?,
    val title: String = "",
    val cardCount: Int = 0,
    val contentHash: String = ""
)

/**
 * Lightweight listing entry used by Settings so large HTML bodies are not loaded
 * just to display the last imported page and its timestamp.
 */
data class ImportedPageSummary(
    val url: String,
    val importedAtMillis: Long,
    val pageType: ImportedPageType?,
    val htmlChars: Int,
    val title: String = "",
    val cardCount: Int = 0
)

sealed class ImportSaveResult {
    data class Success(
        val snapshot: ImportedPageSnapshot,
        val changed: Boolean = true
    ) : ImportSaveResult()
    data class Rejected(val message: String) : ImportSaveResult()
}

/**
 * Result of looking up the canonical homepage snapshot. Distinguishes a missing
 * homepage from an expired snapshot, a page of the wrong type, and a homepage capture
 * that contains no recognized listing cards, so callers never substitute an unrelated
 * detail/search snapshot or silently accept an empty homepage.
 */
sealed class HomepageSnapshotLookup {
    data class Found(val snapshot: ImportedPageSnapshot) : HomepageSnapshotLookup()
    object Missing : HomepageSnapshotLookup()
    data class Expired(val importedAtMillis: Long) : HomepageSnapshotLookup()
    data class WrongPageType(val pageType: ImportedPageType?) : HomepageSnapshotLookup()
    data class NoCards(val url: String) : HomepageSnapshotLookup()
}

/**
 * Tiny key/value persistence abstraction for imported snapshots so the store,
 * limits, and expiration rules are unit-testable without Android file storage.
 */
interface ImportedPageStorage {
    fun keys(): Set<String>
    fun read(key: String): String?
    fun write(key: String, value: String)
    fun delete(key: String)
    fun clear()
}

/**
 * App-private file storage for imported snapshots. Each entry is a small text file
 * named by the SHA-256 of its canonical URL; no cookies or tokens are ever written.
 */
class FileImportedPageStorage(private val directory: File) : ImportedPageStorage {
    private fun fileFor(key: String): File = File(directory, key)

    override fun keys(): Set<String> {
        return try {
            directory.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".tmp") }
                ?.map { it.name }
                ?.toSet()
                .orEmpty()
        } catch (_: Exception) {
            emptySet()
        }
    }

    override fun read(key: String): String? {
        return try {
            val file = fileFor(key)
            if (file.isFile) file.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    override fun write(key: String, value: String) {
        try {
            directory.mkdirs()
            val target = fileFor(key)
            val tmp = File(directory, "$key.tmp")
            tmp.writeText(value, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(value, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            // Storage failures are reported later by find()/list() as missing snapshots.
        }
    }

    override fun delete(key: String) {
        try {
            val file = fileFor(key)
            if (file.isFile) file.delete()
        } catch (_: Exception) {
        }
    }

    override fun clear() {
        try {
            directory.listFiles()?.forEach { it.delete() }
        } catch (_: Exception) {
        }
    }
}

/**
 * Bounded store for manually imported UncutMaza page snapshots.
 *
 * Policy:
 * - Only pages on the UncutMaza HTTPS site (`https://uncutmaza.cc`, with `www.` folded
 *   to the canonical apex host) are accepted. The root URL is canonicalized to
 *   `https://uncutmaza.cc/` and search query parameters (`?s=...`) are preserved.
 * - Imports are validated by document structure and meaningful content: an empty
 *   HTML skeleton (such as `<html><head></head><body></body></html>`), non-HTML
 *   content, unsupported pages without `a[data-title]` cards or `h1.entry-title`,
 *   oversized pages, and Cloudflare interstitial pages are rejected.
 * - At most [MAX_SNAPSHOTS] snapshots are kept (oldest evicted) and each snapshot
 *   expires after [EXPIRATION_MILLIS].
 * - Snapshots are matched strictly by canonical URL; an unrelated snapshot is never
 *   substituted for a requested page.
 */
class ImportedPagesStore(
    private val storage: ImportedPageStorage,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private sealed class ContentValidation {
        data class Valid(
            val pageType: ImportedPageType,
            val title: String,
            val cardCount: Int
        ) : ContentValidation()

        data class Invalid(val message: String) : ContentValidation()
    }

    fun save(rawUrl: String?, rawHtml: String?): ImportSaveResult {
        val canonical = canonicalize(rawUrl)
            ?: return ImportSaveResult.Rejected(
                "Only pages on https://uncutmaza.cc can be imported."
            )
        val html = rawHtml ?: return ImportSaveResult.Rejected(EMPTY_HTML_MESSAGE)
        if (html.isBlank()) return ImportSaveResult.Rejected(EMPTY_HTML_MESSAGE)
        if (html.length > MAX_HTML_CHARS) {
            return ImportSaveResult.Rejected(
                "Page HTML is too large to store (${html.length} chars; limit $MAX_HTML_CHARS)."
            )
        }
        val trimmed = html.trimStart()
        val lower = trimmed.take(4096).lowercase(Locale.US)
        if (!trimmed.startsWith("<") ||
            (!lower.contains("<html") && !lower.contains("<body"))
        ) {
            return ImportSaveResult.Rejected(
                "The captured content was not a complete HTML document."
            )
        }

        return when (val validation = validateContent(canonical, html)) {
            is ContentValidation.Invalid -> ImportSaveResult.Rejected(validation.message)
            is ContentValidation.Valid -> {
                val hash = contentHash(html)
                val key = keyFor(canonical)
                val now = clock()
                val existing = deserialize(storage.read(key))
                if (existing != null &&
                    existing.url == canonical &&
                    !isExpired(existing, now) &&
                    existing.contentHash.ifBlank { contentHash(existing.html) } == hash
                ) {
                    // Identical content must not replace the stored snapshot or extend its
                    // expiry; callers can use changed=false to skip repeated UI refreshes.
                    val unchanged = existing.copy(
                        pageType = validation.pageType,
                        title = validation.title,
                        cardCount = validation.cardCount,
                        contentHash = hash
                    )
                    return ImportSaveResult.Success(unchanged, changed = false)
                }
                val snapshot = ImportedPageSnapshot(
                    url = canonical,
                    html = html,
                    importedAtMillis = now,
                    pageType = validation.pageType,
                    title = validation.title,
                    cardCount = validation.cardCount,
                    contentHash = hash
                )
                storage.write(key, serialize(snapshot))
                prune(now)
                ImportSaveResult.Success(snapshot, changed = true)
            }
        }
    }

    /**
     * Returns the stored snapshot only when its canonical URL exactly matches the
     * requested page and the stored HTML still passes import validation. Expired,
     * corrupt, or invalid legacy entries (for example an empty document skeleton saved
     * by an earlier version) are removed and reported as missing.
     */
    fun find(rawUrl: String?): ImportedPageSnapshot? {
        val canonical = canonicalize(rawUrl) ?: return null
        val key = keyFor(canonical)
        val raw = storage.read(key) ?: return null
        val snapshot = deserialize(raw)
        if (snapshot == null || snapshot.url != canonical || isExpired(snapshot, clock())) {
            storage.delete(key)
            return null
        }
        val validation = validateContent(canonical, snapshot.html)
        if (validation !is ContentValidation.Valid) {
            storage.delete(key)
            return null
        }
        return snapshot.copy(
            pageType = validation.pageType,
            title = validation.title,
            cardCount = validation.cardCount,
            contentHash = snapshot.contentHash.ifBlank { contentHash(snapshot.html) }
        )
    }

    /**
     * Explicit homepage lookup for the canonical root URL only:
     * `https://uncutmaza.cc/`. Detail and search snapshots are never returned or
     * substituted, even if a snapshot somehow occupies the root key. Expired,
     * corrupt, or wrong-type entries are reported distinctly instead of as a valid
     * homepage.
     */
    fun findHomepage(): HomepageSnapshotLookup {
        val root = SITE_HOME_URL
        val key = keyFor(root)
        val raw = storage.read(key) ?: return HomepageSnapshotLookup.Missing
        val snapshot = deserialize(raw)
        if (snapshot == null || snapshot.url != root) {
            storage.delete(key)
            return HomepageSnapshotLookup.Missing
        }
        if (isExpired(snapshot, clock())) {
            storage.delete(key)
            return HomepageSnapshotLookup.Expired(snapshot.importedAtMillis)
        }
        if (snapshot.pageType == ImportedPageType.DETAIL ||
            snapshot.pageType == ImportedPageType.SEARCH
        ) {
            // A detail/search page must never be used as the homepage listing.
            return HomepageSnapshotLookup.WrongPageType(snapshot.pageType)
        }
        val validation = validateContent(root, snapshot.html)
        if (validation is ContentValidation.Valid) {
            if (validation.pageType != ImportedPageType.LISTING) {
                return HomepageSnapshotLookup.WrongPageType(validation.pageType)
            }
            return HomepageSnapshotLookup.Found(
                snapshot.copy(
                    pageType = validation.pageType,
                    title = validation.title,
                    cardCount = validation.cardCount,
                    contentHash = snapshot.contentHash.ifBlank { contentHash(snapshot.html) }
                )
            )
        }
        val cards = CrestParser.parseListingHtml(snapshot.html, root)
        if (cards.isEmpty()) {
            val document = Jsoup.parse(snapshot.html, root)
            if (CrestParser.looksLikeChallengePage(document)) {
                storage.delete(key)
                return HomepageSnapshotLookup.Missing
            }
            return HomepageSnapshotLookup.NoCards(root)
        }
        storage.delete(key)
        return HomepageSnapshotLookup.Missing
    }

    fun list(): List<ImportedPageSummary> {
        return loadValidEntries(clock())
            .map { (_, snapshot) ->
                ImportedPageSummary(
                    url = snapshot.url,
                    importedAtMillis = snapshot.importedAtMillis,
                    pageType = snapshot.pageType,
                    htmlChars = snapshot.html.length,
                    title = snapshot.title,
                    cardCount = snapshot.cardCount
                )
            }
            .sortedByDescending { it.importedAtMillis }
    }

    fun lastImported(): ImportedPageSummary? = list().firstOrNull()

    fun clear() {
        storage.clear()
    }

    private fun prune(now: Long) {
        loadValidEntries(now)
    }

    /**
     * Loads, validates, and prunes all stored snapshots. Returns only valid,
     * unexpired entries within the retention count.
     */
    private fun loadValidEntries(now: Long): List<Pair<String, ImportedPageSnapshot>> {
        val entries = storage.keys().mapNotNull { key ->
            val snapshot = deserialize(storage.read(key))
            if (snapshot == null) {
                storage.delete(key)
                null
            } else {
                key to snapshot
            }
        }
        val valid = mutableListOf<Pair<String, ImportedPageSnapshot>>()
        for ((key, snapshot) in entries) {
            if (isExpired(snapshot, now)) {
                storage.delete(key)
                continue
            }
            val validation = validateContent(snapshot.url, snapshot.html)
            if (validation !is ContentValidation.Valid) {
                storage.delete(key)
                continue
            }
            valid.add(
                key to snapshot.copy(
                    pageType = validation.pageType,
                    title = validation.title,
                    cardCount = validation.cardCount,
                    contentHash = snapshot.contentHash.ifBlank { contentHash(snapshot.html) }
                )
            )
        }
        if (valid.size > MAX_SNAPSHOTS) {
            valid.sortedByDescending { it.second.importedAtMillis }
                .drop(MAX_SNAPSHOTS)
                .forEach { storage.delete(it.first) }
            return valid.sortedByDescending { it.second.importedAtMillis }
                .take(MAX_SNAPSHOTS)
        }
        return valid
    }

    private fun validateContent(canonicalUrl: String, html: String): ContentValidation {
        val document = Jsoup.parse(html, canonicalUrl)
        if (CrestParser.looksLikeChallengePage(document)) {
            return ContentValidation.Invalid(
                "This page still looks like a Cloudflare verification page. Complete " +
                    "verification until the site page is visible, then press Import Current Page again."
            )
        }

        // Single shared strategy: the same detection rules the parser uses for listings.
        val detection = CrestListingCards.detect(document, canonicalUrl)
        val detailTitle = document.selectFirst("h1.entry-title")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val videoCount = document.select("video").size
        val bodyText = document.body().text().trim()
        val hasAnyContent = detection.primaryCardCount > 0 ||
            detection.candidateThumbnailLinks > 0 ||
            detailTitle != null ||
            videoCount > 0 ||
            bodyText.isNotEmpty()

        if (!hasAnyContent) {
            return ContentValidation.Invalid(
                "Import rejected: the captured page is an empty HTML document with no rendered " +
                    "content. The page has not finished rendering. Wait for the website to load, " +
                    "then try importing again."
            )
        }

        val documentTitle = document.title().trim().take(300)
        val parsedCards = detection.items
        val counts = "Candidate anchors found: ${detection.candidateAnchors}, " +
            "candidate thumbnail links found: ${detection.candidateThumbnailLinks}, " +
            "valid cards: ${detection.validCardCount}."
        val reason = detection.reason.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()

        if (isSearchUrl(canonicalUrl)) {
            if (parsedCards.isNotEmpty()) {
                return ContentValidation.Valid(
                    pageType = ImportedPageType.SEARCH,
                    title = documentTitle.ifEmpty { "Search results" },
                    cardCount = parsedCards.size
                )
            }
            if (looksLikeNoResultsText(bodyText)) {
                return ContentValidation.Invalid(
                    "Import rejected: this search results page shows no results for the imported " +
                        "query. Open a search with matching videos, wait for it to load, then try again."
                )
            }
            if (detection.primaryCardCount > 0 || detection.candidateThumbnailLinks > 0) {
                return ContentValidation.Invalid(
                    "Import rejected: this search page contains video cards (a[data-title] or linked " +
                        "thumbnail cards) but none could be parsed (missing title or link). $counts$reason " +
                        "Wait for the results to finish loading and try again."
                )
            }
            return ContentValidation.Invalid(
                "Import rejected: this search page did not contain any video listing cards " +
                    "(a[data-title] or linked thumbnail cards) or a recognizable no-results message. " +
                    "$counts$reason Wait for the results to load, then try again."
            )
        }

        // The canonical root is the homepage and must contain recognized listing cards.
        // A detail title (even with related recommendation cards) is rejected rather than
        // being accepted as the homepage listing.
        if (canonicalUrl == SITE_HOME_URL) {
            if (detailTitle != null) {
                return ContentValidation.Invalid(
                    "Import rejected: this page has a video detail heading (h1.entry-title), " +
                        "not the homepage listing. Wait for the homepage video listing to appear, then try again."
                )
            }
            if (parsedCards.isNotEmpty()) {
                // Structural fallback cards on the homepage require the recognizable listing
                // heading so a heading-less page with incidental linked thumbnails is never
                // accepted as the homepage listing.
                if (detection.usedStructuralFallback &&
                    !CrestListingCards.hasListingHeading(document)
                ) {
                    return ContentValidation.Invalid(
                        "Import rejected: the homepage has linked thumbnail cards but no " +
                            "recognizable listing heading (such as \"Latest videos\"). $counts$reason " +
                            "Wait for the video listing to appear, then try again."
                    )
                }
                return ContentValidation.Valid(
                    pageType = ImportedPageType.LISTING,
                    title = documentTitle.ifEmpty { "Homepage" },
                    cardCount = parsedCards.size
                )
            }
            if (detection.primaryCardCount > 0) {
                return ContentValidation.Invalid(
                    "Import rejected: video listing cards (a[data-title]) were found but none could be " +
                        "parsed (missing title or link). $counts$reason Wait for the homepage to finish " +
                        "rendering and try again."
                )
            }
            return ContentValidation.Invalid(
                "Import rejected: the homepage has no video listing cards (a[data-title] or linked " +
                    "thumbnail cards) or detail title (h1.entry-title). $counts$reason Wait for the " +
                    "video listing to appear, then try again."
            )
        }

        // A detail page stays classified as DETAIL even when it also contains related
        // video cards, so it can never masquerade as a homepage/listing snapshot.
        if (detailTitle != null) {
            return ContentValidation.Valid(
                pageType = ImportedPageType.DETAIL,
                title = documentTitle.ifEmpty { detailTitle },
                cardCount = 0
            )
        }
        if (parsedCards.isNotEmpty()) {
            return ContentValidation.Valid(
                pageType = ImportedPageType.LISTING,
                title = documentTitle.ifEmpty { "Listing page" },
                cardCount = parsedCards.size
            )
        }
        if (detection.primaryCardCount > 0 || detection.candidateThumbnailLinks > 0) {
            return ContentValidation.Invalid(
                "Import rejected: video listing cards (a[data-title] or linked thumbnail cards) were " +
                    "found but none could be parsed (missing title or link). $counts$reason Wait for " +
                    "the page to finish rendering and try again."
            )
        }
        return ContentValidation.Invalid(
            "Import rejected: no video listing cards (a[data-title] or linked thumbnail cards) or " +
                "detail title (h1.entry-title) were found. $counts$reason This is not a supported " +
                "UncutMaza listing, search results, or detail page."
        )
    }

    private fun isExpired(snapshot: ImportedPageSnapshot, now: Long): Boolean {
        return now - snapshot.importedAtMillis > EXPIRATION_MILLIS
    }

    private fun serialize(snapshot: ImportedPageSnapshot): String {
        val titleBytes = snapshot.title.toByteArray(Charsets.UTF_8)
        val encodedTitle = Base64.getEncoder().encodeToString(titleBytes)
        return buildString {
            append(FORMAT_HEADER_V3).append('\n')
            append(snapshot.url).append('\n')
            append(snapshot.importedAtMillis).append('\n')
            append(snapshot.pageType?.name.orEmpty()).append('\n')
            append(snapshot.cardCount).append('\n')
            append(encodedTitle).append('\n')
            append(snapshot.contentHash.ifBlank { contentHash(snapshot.html) }).append('\n')
            append(snapshot.html)
        }
    }

    private fun splitHeader(raw: String, lineCount: Int): Pair<List<String>, String>? {
        var index = 0
        val lines = mutableListOf<String>()
        repeat(lineCount) {
            val newline = raw.indexOf('\n', index)
            if (newline < 0) return null
            lines.add(raw.substring(index, newline))
            index = newline + 1
        }
        return lines to raw.substring(index)
    }

    private fun deserialize(raw: String?): ImportedPageSnapshot? {
        if (raw == null) return null
        return when {
            raw.startsWith("$FORMAT_HEADER_V3\n") -> {
                val (lines, html) = splitHeader(raw, 7) ?: return null
                val url = lines[1]
                val importedAt = lines[2].toLongOrNull() ?: return null
                val pageType = parsePageType(lines[3])
                val cardCount = lines[4].toIntOrNull()?.coerceAtLeast(0) ?: return null
                val title = try {
                    String(Base64.getDecoder().decode(lines[5]), Charsets.UTF_8)
                } catch (_: Exception) {
                    return null
                }
                val storedHash = lines[6].takeIf { it.matches(Regex("[0-9a-f]{64}")) }.orEmpty()
                if (url.isBlank() || html.isBlank()) return null
                if (canonicalize(url) != url) return null
                ImportedPageSnapshot(
                    url,
                    html,
                    importedAt,
                    pageType,
                    title,
                    cardCount,
                    storedHash.ifBlank { contentHash(html) }
                )
            }
            raw.startsWith("$FORMAT_HEADER\n") -> {
                // v4.5 format has no stored hash; derive it from the HTML for deduplication.
                val (lines, html) = splitHeader(raw, 6) ?: return null
                val url = lines[1]
                val importedAt = lines[2].toLongOrNull() ?: return null
                val pageType = parsePageType(lines[3])
                val cardCount = lines[4].toIntOrNull()?.coerceAtLeast(0) ?: return null
                val title = try {
                    String(Base64.getDecoder().decode(lines[5]), Charsets.UTF_8)
                } catch (_: Exception) {
                    return null
                }
                if (url.isBlank() || html.isBlank()) return null
                if (canonicalize(url) != url) return null
                ImportedPageSnapshot(
                    url,
                    html,
                    importedAt,
                    pageType,
                    title,
                    cardCount,
                    contentHash(html)
                )
            }
            else -> {
                // Legacy v4.1 format: url, timestamp, pageType, html. Re-validated by callers,
                // so old invalid entries (such as the 39-char empty document) are discarded.
                val (lines, html) = splitHeader(raw, 3) ?: return null
                val url = lines[0]
                val importedAt = lines[1].toLongOrNull() ?: return null
                if (url.isBlank() || html.isBlank()) return null
                if (canonicalize(url) != url) return null
                ImportedPageSnapshot(
                    url,
                    html,
                    importedAt,
                    parsePageType(lines[2]),
                    "",
                    0,
                    contentHash(html)
                )
            }
        }
    }

    companion object {
        const val SITE_HOME_URL = "https://uncutmaza.cc/"
        const val CANONICAL_HOST = "uncutmaza.cc"
        const val MAX_SNAPSHOTS = 8
        const val MAX_HTML_CHARS = 1_500_000
        const val EXPIRATION_MILLIS = 24L * 60L * 60L * 1000L
        private const val FORMAT_HEADER = "CREST2"
        private const val FORMAT_HEADER_V3 = "CREST3"

        private val ALLOWED_HOSTS = setOf(CANONICAL_HOST, "www.$CANONICAL_HOST")
        private const val EMPTY_HTML_MESSAGE =
            "The rendered page HTML was empty. Wait for the page to finish loading and try again."

        private val NO_RESULTS_PATTERNS = listOf(
            "no results",
            "nothing found",
            "nothing matched",
            "no posts found",
            "no matches",
            "couldn't find",
            "could not find",
            "did not find",
            "not found any",
            "no videos found",
            "no video found",
            "no content found",
            "try another search",
            "try a different search",
            "try different keywords",
            "0 results",
            "zero results",
            "search returned no"
        )

        /**
         * Accepts only HTTPS pages on the UncutMaza site and returns a canonical URL
         * (lowercase scheme/host, `www.` folded to apex, default port removed, fragment
         * dropped, root normalized to `/`, trailing slash removed on other paths).
         * Query parameters (including `?s=...`) are preserved. Returns null for any other
         * scheme, host, port, embedded user-info, or malformed/control-character input.
         */
        fun canonicalize(rawUrl: String?): String? {
            val trimmed = rawUrl?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return null
            }
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            if (uri.rawUserInfo != null) return null
            val host = uri.host?.lowercase(Locale.US) ?: return null
            if (host !in ALLOWED_HOSTS) return null
            if (uri.port != -1 && uri.port != 443) return null

            val rawPath = uri.rawPath.orEmpty()
            val path = if (rawPath.isEmpty() || rawPath == "/") {
                "/"
            } else {
                rawPath.trimEnd('/').ifEmpty { "/" }
            }
            val query = uri.rawQuery
            return buildString {
                append("https://").append(CANONICAL_HOST).append(path)
                if (!query.isNullOrEmpty()) {
                    append('?').append(query)
                }
            }
        }

        fun isAllowedUrl(rawUrl: String?): Boolean = canonicalize(rawUrl) != null

        /** Stable SHA-256 hex digest of captured HTML used only for local deduplication. */
        fun contentHash(html: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(html.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        /** True when the canonical URL has a non-empty `s` search query parameter. */
        fun isSearchUrl(rawUrl: String?): Boolean {
            val canonical = canonicalize(rawUrl) ?: return false
            val rawQuery = try {
                URI(canonical).rawQuery
            } catch (_: Exception) {
                null
            } ?: return false
            return rawQuery.split('&').any { segment ->
                segment.contains('=') && segment.substringBefore('=') == "s"
            }
        }

        /**
         * Recognizes common WordPress "no results" search messages in rendered page text.
         */
        fun looksLikeNoResultsText(text: String?): Boolean {
            val normalized = text
                ?.lowercase(Locale.US)
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                .orEmpty()
            if (normalized.isEmpty()) return false
            return NO_RESULTS_PATTERNS.any { normalized.contains(it) }
        }

        /**
         * True when the HTML has no rendered content at all (blank, the 39-character
         * empty document skeleton, or a document with an empty body and no listing/detail
         * markers). Used by the WebView readiness wait and as a store rejection guard.
         */
        fun isEmptyDocumentSkeleton(html: String?): Boolean {
            val text = html?.trim().orEmpty()
            if (text.isEmpty()) return true
            val document = try {
                Jsoup.parse(text)
            } catch (_: Exception) {
                return true
            }
            return document.select("a[data-title]").isEmpty() &&
                document.select(".videos-list article.loop-video").isEmpty() &&
                document.selectFirst("h1.entry-title")?.text()?.trim().isNullOrEmpty() &&
                document.select("video").isEmpty() &&
                document.body().text().trim().isEmpty()
        }

        fun formatTimestamp(millis: Long): String {
            return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))
        }

        private fun parsePageType(name: String): ImportedPageType? {
            return if (name.isBlank()) {
                null
            } else {
                ImportedPageType.values().firstOrNull { it.name == name }
            }
        }

        private fun keyFor(canonicalUrl: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonicalUrl.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Process-wide access point for imported page snapshots. Initialized from the plugin
 * with app-private file storage; tests inject a store with in-memory storage instead.
 */
object CrestImportedPages {
    @Volatile
    private var store: ImportedPagesStore? = null

    fun init(context: Context) {
        val directory = File(context.applicationContext.filesDir, "crest_imported_pages")
        store = ImportedPagesStore(FileImportedPageStorage(directory))
    }

    internal fun initForTest(customStore: ImportedPagesStore?) {
        store = customStore
    }

    fun isAllowedUrl(rawUrl: String?): Boolean = ImportedPagesStore.isAllowedUrl(rawUrl)

    fun canonicalize(rawUrl: String?): String? = ImportedPagesStore.canonicalize(rawUrl)

    fun save(rawUrl: String?, rawHtml: String?): ImportSaveResult {
        val current = store
            ?: return ImportSaveResult.Rejected("Imported page storage is not initialized.")
        return current.save(rawUrl, rawHtml)
    }

    fun find(url: String?): ImportedPageSnapshot? = store?.find(url)

    fun lookupHomepage(): HomepageSnapshotLookup =
        store?.findHomepage() ?: HomepageSnapshotLookup.Missing

    fun list(): List<ImportedPageSummary> = store?.list().orEmpty()

    fun lastImported(): ImportedPageSummary? = store?.lastImported()

    fun clear() {
        store?.clear()
    }
}
