package com.crest

import android.os.SystemClock

/** User-facing loading states. Labels are exact and deliberately honest. */
enum class CrestBrowserState(val label: String) {
    INITIALIZING("Initializing browser"),
    CONNECTING("Connecting to website"),
    RENDERING("Rendering page"),
    VISIBLE("Page visible"),
    READY("Page ready"),
    FAILED("Connection failed")
}

/** Pure status/duration formatting so elapsed loading time can be unit tested. */
object CrestBrowserStatus {
    fun formatDuration(elapsedMs: Long): String {
        val safe = elapsedMs.coerceAtLeast(0L)
        if (safe < 60_000L) {
            val tenths = safe / 100L
            return "${tenths / 10}.${tenths % 10}s"
        }
        val totalSeconds = safe / 1000L
        val seconds = (totalSeconds % 60L).toString().padStart(2, '0')
        return "${totalSeconds / 60L}m ${seconds}s"
    }

    fun line(state: CrestBrowserState, elapsedMs: Long? = null, detail: String? = null): String {
        val head = if (elapsedMs == null) {
            state.label
        } else {
            "${state.label} — ${formatDuration(elapsedMs)}"
        }
        return if (detail.isNullOrBlank()) head else "$head — $detail"
    }
}

/**
 * Separate-stage timing recorder using [SystemClock.elapsedRealtime] in production.
 * The clock is injectable for deterministic tests. [diagnostics] emits only labels and
 * milliseconds — never URLs, titles, page text, cookies, or credentials.
 */
class CrestWebViewTiming(
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val originMs = clock()
    private var initMs: Long? = null
    private var navStartMs: Long? = null
    private var firstVisibleMs: Long? = null
    private var pageCompleteMs: Long? = null
    private var importReadyMs: Long? = null
    private var htmlImportMs: Long? = null

    var state: CrestBrowserState = CrestBrowserState.INITIALIZING
        private set

    fun markInitialized(durationMs: Long) {
        initMs = durationMs.coerceAtLeast(0L)
    }

    fun markNavigationStarted() {
        navStartMs = elapsedSinceOrigin()
        firstVisibleMs = null
        pageCompleteMs = null
        importReadyMs = null
        htmlImportMs = null
        state = CrestBrowserState.CONNECTING
    }

    fun markRendering() {
        if (state != CrestBrowserState.VISIBLE && state != CrestBrowserState.READY) {
            state = CrestBrowserState.RENDERING
        }
    }

    fun markFirstVisible() {
        if (firstVisibleMs == null) firstVisibleMs = elapsedSinceOrigin()
        if (pageCompleteMs == null) state = CrestBrowserState.VISIBLE
    }

    fun markPageFinished() {
        if (pageCompleteMs == null) pageCompleteMs = elapsedSinceOrigin()
        state = CrestBrowserState.READY
    }

    fun markRestoredPageReady() {
        if (pageCompleteMs == null) pageCompleteMs = elapsedSinceOrigin()
        state = CrestBrowserState.READY
    }

    fun markFailed() {
        state = CrestBrowserState.FAILED
    }

    fun markImportReady() {
        if (importReadyMs == null) importReadyMs = elapsedSinceOrigin()
    }

    fun markHtmlImportDuration(durationMs: Long) {
        htmlImportMs = durationMs.coerceAtLeast(0L)
    }

    fun elapsedSinceOrigin(): Long = (clock() - originMs).coerceAtLeast(0L)

    fun elapsedLoadingMs(): Long =
        navStartMs?.let { (elapsedSinceOrigin() - it).coerceAtLeast(0L) } ?: elapsedSinceOrigin()

    /** Sanitized single-line timing diagnostics. */
    fun diagnostics(): String {
        fun offset(value: Long?): String =
            value?.let { "+${it.coerceAtLeast(0L)}ms" } ?: "n/a"

        fun duration(value: Long?): String =
            value?.let { "${it.coerceAtLeast(0L)}ms" } ?: "n/a"

        return "CrestWebView timing: init=${duration(initMs)}; " +
            "navigationStart=${offset(navStartMs)}; " +
            "firstVisible=${offset(firstVisibleMs)}; " +
            "mainFrameComplete=${offset(pageCompleteMs)}; " +
            "importReadiness=${offset(importReadyMs)}; " +
            "htmlImport=${duration(htmlImportMs)}"
    }
}
