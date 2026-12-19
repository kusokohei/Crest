package com.crest

import android.content.Context
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.text.SimpleDateFormat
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
    val pageType: ImportedPageType?
)

/**
 * Lightweight listing entry used by Settings so large HTML bodies are not loaded
 * just to display the last imported page and its timestamp.
 */
data class ImportedPageSummary(
    val url: String,
    val importedAtMillis: Long,
    val pageType: ImportedPageType?,
    val htmlChars: Int
)

sealed class ImportSaveResult {
    data class Success(val snapshot: ImportedPageSnapshot) : ImportSaveResult()
    data class Rejected(val message: String) : ImportSaveResult()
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
 *   to the canonical apex host) are accepted.
 * - Empty HTML, non-HTML content, oversized pages, and unfinished Cloudflare
 *   verification pages are rejected.
 * - At most [MAX_SNAPSHOTS] snapshots are kept (oldest evicted) and each snapshot
 *   expires after [EXPIRATION_MILLIS].
 * - Snapshots are matched strictly by canonical URL; an unrelated snapshot is never
 *   substituted for a requested page.
 */
class ImportedPagesStore(
    private val storage: ImportedPageStorage,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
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

        val document = Jsoup.parse(html, canonical)
        if (CrestParser.looksLikeChallengePage(document)) {
            return ImportSaveResult.Rejected(
                "This page still looks like a Cloudflare verification page. Complete " +
                    "verification until the site page is visible, then press Import Current Page again."
            )
        }

        val snapshot = ImportedPageSnapshot(
            url = canonical,
            html = html,
            importedAtMillis = clock(),
            pageType = detectPageType(document, canonical)
        )
        storage.write(keyFor(canonical), serialize(snapshot))
        prune(clock())
        return ImportSaveResult.Success(snapshot)
    }

    /**
     * Returns the stored snapshot only when its canonical URL exactly matches the
     * requested page. Expired or corrupt entries are removed and reported as missing.
     */
    fun find(rawUrl: String?): ImportedPageSnapshot? {
        val canonical = canonicalize(rawUrl) ?: return null
        val key = keyFor(canonical)
        val raw = storage.read(key) ?: return null
        val snapshot = deserialize(raw)
        if (snapshot == null || snapshot.url != canonical) {
            storage.delete(key)
            return null
        }
        if (isExpired(snapshot, clock())) {
            storage.delete(key)
            return null
        }
        return snapshot
    }

    fun list(): List<ImportedPageSummary> {
        prune(clock())
        return storage.keys().mapNotNull { key ->
            val snapshot = deserialize(storage.read(key)) ?: return@mapNotNull null
            ImportedPageSummary(
                url = snapshot.url,
                importedAtMillis = snapshot.importedAtMillis,
                pageType = snapshot.pageType,
                htmlChars = snapshot.html.length
            )
        }.sortedByDescending { it.importedAtMillis }
    }

    fun lastImported(): ImportedPageSummary? = list().firstOrNull()

    fun clear() {
        storage.clear()
    }

    private fun prune(now: Long) {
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
            } else {
                valid.add(key to snapshot)
            }
        }
        if (valid.size > MAX_SNAPSHOTS) {
            valid.sortedByDescending { it.second.importedAtMillis }
                .drop(MAX_SNAPSHOTS)
                .forEach { storage.delete(it.first) }
        }
    }

    private fun isExpired(snapshot: ImportedPageSnapshot, now: Long): Boolean {
        return now - snapshot.importedAtMillis > EXPIRATION_MILLIS
    }

    private fun serialize(snapshot: ImportedPageSnapshot): String {
        return buildString {
            append(snapshot.url).append('\n')
            append(snapshot.importedAtMillis).append('\n')
            append(snapshot.pageType?.name.orEmpty()).append('\n')
            append(snapshot.html)
        }
    }

    private fun deserialize(raw: String?): ImportedPageSnapshot? {
        if (raw == null) return null
        val first = raw.indexOf('\n')
        if (first < 0) return null
        val second = raw.indexOf('\n', first + 1)
        if (second < 0) return null
        val third = raw.indexOf('\n', second + 1)
        if (third < 0) return null

        val url = raw.substring(0, first)
        val importedAt = raw.substring(first + 1, second).toLongOrNull() ?: return null
        val typeName = raw.substring(second + 1, third)
        val pageType = if (typeName.isBlank()) {
            null
        } else {
            ImportedPageType.values().firstOrNull { it.name == typeName }
        }
        val html = raw.substring(third + 1)
        if (url.isBlank() || html.isBlank()) return null
        if (canonicalize(url) != url) return null
        return ImportedPageSnapshot(url, html, importedAt, pageType)
    }

    companion object {
        const val SITE_HOME_URL = "https://uncutmaza.cc/"
        const val CANONICAL_HOST = "uncutmaza.cc"
        const val MAX_SNAPSHOTS = 8
        const val MAX_HTML_CHARS = 1_500_000
        const val EXPIRATION_MILLIS = 24L * 60L * 60L * 1000L

        private val ALLOWED_HOSTS = setOf(CANONICAL_HOST, "www.$CANONICAL_HOST")
        private const val EMPTY_HTML_MESSAGE =
            "The rendered page HTML was empty. Wait for the page to finish loading and try again."

        /**
         * Accepts only HTTPS pages on the UncutMaza site and returns a canonical URL
         * (lowercase scheme/host, `www.` folded to apex, default port removed, fragment
         * dropped, trailing slash removed except for root). Returns null for any other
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

        fun formatTimestamp(millis: Long): String {
            return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))
        }

        private fun keyFor(canonicalUrl: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonicalUrl.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun detectPageType(document: Document, canonicalUrl: String): ImportedPageType? {
            val isSearch = try {
                URI(canonicalUrl).rawQuery
                    ?.split('&')
                    ?.any { it.substringBefore('=') == "s" } == true
            } catch (_: Exception) {
                false
            }
            val hasCards = document.selectFirst("a[data-title]") != null
            val hasDetailTitle = document
                .selectFirst("h1.entry-title")
                ?.text()
                ?.trim()
                ?.isNotEmpty() == true

            return when {
                isSearch -> ImportedPageType.SEARCH
                hasDetailTitle -> ImportedPageType.DETAIL
                hasCards -> ImportedPageType.LISTING
                else -> null
            }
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

    fun list(): List<ImportedPageSummary> = store?.list().orEmpty()

    fun lastImported(): ImportedPageSummary? = store?.lastImported()

    fun clear() {
        store?.clear()
    }
}
