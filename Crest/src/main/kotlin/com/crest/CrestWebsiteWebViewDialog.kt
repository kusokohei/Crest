package com.crest

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import com.fasterxml.jackson.databind.ObjectMapper

/**
 * Structured result of the on-demand JavaScript probe run by the visible browser.
 * The probe observes the current document only; it never reads cookies or storage.
 */
data class WebViewPageProbe(
    val url: String,
    val title: String,
    val readyState: String,
    val html: String,
    val bodyTextLength: Int,
    val cardCount: Int,
    val hasDetailTitle: Boolean,
    val videoCount: Int,
    val bodyTextSample: String
) {
    val isComplete: Boolean get() = readyState.equals("complete", ignoreCase = true)

    val hasMeaningfulContent: Boolean
        get() = cardCount > 0 || hasDetailTitle || videoCount > 0 || bodyTextLength > 0
}

/**
 * Pure helper for decoding the JSON returned by [WebView.evaluateJavascript].
 * Every callback value is decoded exactly once; a JSON-encoded string is never
 * accepted as page HTML.
 */
object CrestJavascriptResult {
    private val mapper = ObjectMapper()

    /**
     * Decodes a JSON string literal produced by `evaluateJavascript`. Returns null for
     * `"null"`, non-string JSON values, or malformed/error output.
     */
    fun decodeString(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        if (!trimmed.startsWith("\"")) return null
        return try {
            mapper.readValue(trimmed, String::class.java)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decodes the structured probe object returned by [CrestImportReadiness.PROBE_SCRIPT].
     * The callback value is JSON: an object whose string fields (including `html`) are
     * decoded in a single pass. Returns null for `null`, error output, JSON string
     * literals (including double-encoded payloads), non-objects, or objects whose `html`
     * field is not a JSON string.
     */
    fun decodeProbe(raw: String?): WebViewPageProbe? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return try {
            val node = mapper.readTree(trimmed)
            if (node == null || !node.isObject) return null
            val htmlNode = node.get("html")
            if (htmlNode == null || !htmlNode.isTextual) return null

            fun text(name: String): String {
                val value = node.get(name)
                return if (value != null && value.isTextual) value.asText() else ""
            }

            fun number(name: String): Int {
                val value = node.get(name)
                return if (value != null && value.isNumber) {
                    value.asInt().coerceAtLeast(0)
                } else {
                    0
                }
            }

            fun flag(name: String): Boolean {
                val value = node.get(name)
                return value != null && value.isBoolean && value.asBoolean()
            }

            WebViewPageProbe(
                url = text("url"),
                title = text("title"),
                readyState = text("readyState"),
                html = htmlNode.asText(),
                bodyTextLength = number("bodyTextLength"),
                cardCount = number("cardCount"),
                hasDetailTitle = flag("hasDetailTitle"),
                videoCount = number("videoCount"),
                bodyTextSample = text("bodyTextSample").take(400)
            )
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Pure readiness rules for deciding whether the current WebView document has finished
 * rendering enough to be handed to the import store. Android-free for unit tests.
 */
object CrestImportReadiness {
    /** Maximum time to wait after navigation completes for rendered content. */
    const val MAX_RENDER_WAIT_MS = 8000L
    /** Short interval between readiness probes. */
    const val POLL_INTERVAL_MS = 400L
    const val RENDERING_MESSAGE =
        "The page has not finished rendering. Wait for the website to load, then try importing again."

    enum class Readiness { READY, INVALID_URL, WAIT }

    /**
     * Probe script evaluated only after the user presses Import Current Page. It returns
     * a structured snapshot of the rendered document; no cookies, localStorage, or
     * credentials are accessed.
     */
    const val PROBE_SCRIPT =
        "(function(){try{" +
            "var d=document;var r=d.documentElement;" +
            "var t=d.body?(d.body.innerText||d.body.textContent||''):'';" +
            "return {" +
            "url:String(location.href||'')," +
            "title:String(d.title||'')," +
            "readyState:String(d.readyState||'')," +
            "html:r?String(r.outerHTML||''):''," +
            "bodyTextLength:t.length," +
            "cardCount:d.querySelectorAll('a[data-title]').length," +
            "hasDetailTitle:!!d.querySelector('h1.entry-title')," +
            "videoCount:d.querySelectorAll('video').length," +
            "bodyTextSample:t.replace(/\\s+/g,' ').slice(0,400)" +
            "};}catch(e){return null;}})()"

    /**
     * True when the navigation has completed (`document.readyState == "complete"`),
     * the URL is on the UncutMaza HTTPS origin, the HTML is not an empty skeleton, and
     * rendered content (listing cards, detail title, video elements, or a recognizable
     * no-results search message) is available.
     */
    fun isReadyForImport(probe: WebViewPageProbe?): Boolean {
        if (probe == null) return false
        if (!probe.isComplete) return false
        if (ImportedPagesStore.canonicalize(probe.url) == null) return false
        if (probe.html.isBlank()) return false
        if (ImportedPagesStore.isEmptyDocumentSkeleton(probe.html)) return false
        if (probe.cardCount > 0 || probe.hasDetailTitle || probe.videoCount > 0) return true
        return ImportedPagesStore.looksLikeNoResultsText(probe.bodyTextSample)
    }

    fun check(probe: WebViewPageProbe?): Readiness {
        if (probe == null) return Readiness.WAIT
        if (probe.url.isNotBlank() && ImportedPagesStore.canonicalize(probe.url) == null) {
            return Readiness.INVALID_URL
        }
        if (!probe.isComplete) return Readiness.WAIT
        if (ImportedPagesStore.canonicalize(probe.url) == null) return Readiness.INVALID_URL
        return if (isReadyForImport(probe)) Readiness.READY else Readiness.WAIT
    }

    /**
     * True when the wait expired with a complete, same-origin document that has
     * meaningful non-skeleton content (for example an unsupported page or a no-results
     * search) so the store can explain why it is rejected instead of showing the
     * generic "not finished rendering" message.
     */
    fun shouldAttemptSaveAfterTimeout(probe: WebViewPageProbe?): Boolean {
        if (probe == null) return false
        if (!probe.isComplete) return false
        if (ImportedPagesStore.canonicalize(probe.url) == null) return false
        if (probe.html.isBlank()) return false
        if (ImportedPagesStore.isEmptyDocumentSkeleton(probe.html)) return false
        return probe.hasMeaningfulContent
    }
}

/**
 * Visible UncutMaza browser for manual Cloudflare verification and browsing.
 *
 * The user completes verification manually, navigates the site, and presses
 * "Import Current Page". Only then is the rendered page probed via a single
 * `evaluateJavascript` call, validated against the UncutMaza HTTPS origin, and saved
 * as a page snapshot for Crest's existing parser.
 *
 * Import Current Page stays disabled while a navigation is in progress. On click, the
 * dialog waits (up to [CrestImportReadiness.MAX_RENDER_WAIT_MS]) for
 * `document.readyState == "complete"` and rendered content such as `a[data-title]`
 * cards or `h1.entry-title` before accepting the page. It never imports the initial
 * empty document or `about:blank`.
 *
 * This dialog never reads or exports cookies, never touches `cf_clearance`, never
 * automates CAPTCHA/Turnstile interaction, and never injects scripts other than the
 * on-demand probe triggered by the Import button.
 */
class CrestWebsiteWebViewDialog : AppCompatDialogFragment() {
    private var webView: WebView? = null
    private var probeWaiter: ProbeWaiter? = null

    /** Invoked on the main thread after a snapshot is saved, so Settings can refresh. */
    var onSnapshotChanged: (() -> Unit)? = null

    /** Invoked on the main thread when the browser dialog is dismissed. */
    var onDialogDismissed: (() -> Unit)? = null

    @SuppressLint("SetJavaScriptEnabled", "SetTextI18n")
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        // Ensure storage is ready even if the settings screen was opened first.
        CrestSettings.init(ctx)
        CrestImportedPages.init(ctx)

        val pad = (12 * resources.displayMetrics.density).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val titleText = TextView(ctx).apply {
            text = "UncutMaza"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val urlText = TextView(ctx).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, 2, 0, 4)
        }
        val progressBar = ProgressBar(
            ctx,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            isIndeterminate = false
            max = 100
            visibility = View.GONE
        }

        val statusText = TextView(ctx).apply {
            textSize = 12f
            setPadding(0, pad / 2, 0, 0)
            text = "Complete verification manually if shown, browse to a page, then press Import Current Page."
        }

        fun showStatus(message: String) {
            statusText.text = message
        }

        val web = WebView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.52f).toInt()
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                loadsImagesAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                // Normal WebView browser storage (cookies/localStorage) is intentionally
                // left enabled and untouched so manual verification persists. Crest never
                // reads, exports, or replays these cookies.
            }
        }
        webView = web

        val importButton = Button(ctx).apply {
            text = "Import Current Page"
        }
        fun setImportEnabled(enabled: Boolean) {
            importButton.isEnabled = enabled
            importButton.alpha = if (enabled) 1f else 0.5f
        }
        setImportEnabled(false)

        // Navigation state: Import stays disabled while a navigation is in progress or
        // when the last main-frame load failed.
        var navigationInProgress = true
        var navigationFailed = false
        var importRunId = 0

        fun cancelProbeWait() {
            probeWaiter?.cancel()
            probeWaiter = null
            importRunId++
        }

        fun allowNavigation(rawUrl: String?): Boolean {
            if (CrestImportedPages.isAllowedUrl(rawUrl)) return true
            showStatus("Blocked navigation: only https://uncutmaza.cc pages are allowed in this browser.")
            return false
        }

        fun saveProbeAndReport(probe: WebViewPageProbe) {
            if (dialog?.isShowing != true) return
            setImportEnabled(true)
            val currentUrl = probe.url
            if (!CrestImportedPages.isAllowedUrl(currentUrl)) {
                showStatus("Import failed: the current page is not an UncutMaza HTTPS page.")
                return
            }
            when (val outcome = CrestImportedPages.save(currentUrl, probe.html)) {
                is ImportSaveResult.Success -> {
                    val snapshot = outcome.snapshot
                    val type = snapshot.pageType?.displayName ?: "Unidentified page"
                    val pageTitle = snapshot.title.ifBlank { "(untitled)" }
                    val safeUrl = CrestAccessDiagnostics.redactSecrets(snapshot.url)
                    val headline = when {
                        snapshot.url == ImportedPagesStore.SITE_HOME_URL ->
                            "Homepage imported successfully — ${snapshot.cardCount} video cards detected."
                        snapshot.pageType == ImportedPageType.SEARCH ->
                            "Search results imported successfully — ${snapshot.cardCount} video cards detected."
                        snapshot.pageType == ImportedPageType.LISTING ->
                            "Listing page imported successfully — ${snapshot.cardCount} video cards detected."
                        snapshot.pageType == ImportedPageType.DETAIL ->
                            "Detail page imported successfully."
                        else -> "Page imported successfully."
                    }
                    showStatus(
                        "$headline\n" +
                            "Page type: $type\n" +
                            "Page title: $pageTitle\n" +
                            "Video cards: ${snapshot.cardCount}\n" +
                            "HTML size: ${snapshot.html.length} chars\n" +
                            "Canonical URL: $safeUrl\n" +
                            "Imported at: ${ImportedPagesStore.formatTimestamp(snapshot.importedAtMillis)}"
                    )
                    onSnapshotChanged?.invoke()
                    Toast.makeText(ctx.applicationContext, "Page imported", Toast.LENGTH_SHORT).show()
                }

                is ImportSaveResult.Rejected -> {
                    showStatus("Import failed: ${outcome.message}")
                    Toast.makeText(ctx.applicationContext, "Import failed", Toast.LENGTH_SHORT).show()
                }
            }
        }

        importButton.setOnClickListener {
            if (navigationInProgress) {
                showStatus("The page is still loading. Wait for navigation to finish, then try importing again.")
                return@setOnClickListener
            }
            if (navigationFailed) {
                showStatus("Import failed: the page did not load successfully. Reload it, then try again.")
                return@setOnClickListener
            }
            val currentUrl = web.url
            if (!CrestImportedPages.isAllowedUrl(currentUrl)) {
                showStatus("Import failed: the current page is not an UncutMaza HTTPS page.")
                return@setOnClickListener
            }

            cancelProbeWait()
            setImportEnabled(false)
            showStatus("Checking that the page has finished rendering…")
            val runId = importRunId
            val waiter = ProbeWaiter(
                webView = web,
                onReady = { probe ->
                    if (runId == importRunId && dialog?.isShowing == true) {
                        saveProbeAndReport(probe)
                    }
                },
                onInvalidUrl = { _ ->
                    if (runId == importRunId && dialog?.isShowing == true) {
                        setImportEnabled(true)
                        showStatus("Import failed: the current page is not an UncutMaza HTTPS page.")
                    }
                },
                onUnfinished = { probe ->
                    if (runId == importRunId && dialog?.isShowing == true) {
                        when {
                            probe == null -> {
                                setImportEnabled(true)
                                showStatus(
                                    "Import failed: the rendered page could not be read (JavaScript " +
                                        "returned no result). Please try again."
                                )
                            }
                            CrestImportReadiness.shouldAttemptSaveAfterTimeout(probe) -> {
                                // Complete page with content but no supported markers: let the
                                // import store explain precisely why it is rejected.
                                saveProbeAndReport(probe)
                            }
                            else -> {
                                setImportEnabled(true)
                                showStatus(CrestImportReadiness.RENDERING_MESSAGE)
                                Toast.makeText(
                                    ctx.applicationContext,
                                    "Page not ready",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            )
            probeWaiter = waiter
            waiter.start()
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                val safeTitle = title?.trim().orEmpty()
                titleText.text = safeTitle.ifEmpty { "UncutMaza" }
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return !allowNavigation(request?.url?.toString())
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return !allowNavigation(url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                navigationInProgress = true
                navigationFailed = false
                cancelProbeWait()
                setImportEnabled(false)
                progressBar.progress = 0
                progressBar.visibility = View.VISIBLE
                urlText.text = CrestAccessDiagnostics.redactSecrets(url.orEmpty())
                showStatus("Loading…")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progressBar.visibility = View.GONE
                navigationInProgress = false
                if (!CrestImportedPages.isAllowedUrl(url)) {
                    cancelProbeWait()
                    setImportEnabled(false)
                    showStatus("Blocked navigation: only https://uncutmaza.cc pages are allowed in this browser.")
                    return
                }
                val safeTitle = view?.title?.trim().orEmpty()
                titleText.text = safeTitle.ifEmpty { "UncutMaza" }
                urlText.text = CrestAccessDiagnostics.redactSecrets(url.orEmpty())
                if (navigationFailed) {
                    cancelProbeWait()
                    setImportEnabled(false)
                    showStatus("Page failed to load. Reload it, then try importing again.")
                    return
                }
                cancelProbeWait()
                setImportEnabled(true)
                // Remember the last page the user actually visited so reopening the
                // browser resumes there instead of reloading the homepage each time.
                if (CrestImportedPages.isAllowedUrl(url)) {
                    lastVisitedUrl = url
                }
                showStatus("Page loaded. Press Import Current Page to import this exact URL into Crest.")
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    navigationInProgress = false
                    navigationFailed = true
                    cancelProbeWait()
                    setImportEnabled(false)
                    progressBar.visibility = View.GONE
                    val description = CrestAccessDiagnostics.redactSecrets(error?.description?.toString())
                    showStatus("Page failed to load${if (description.isBlank()) "" else ": $description"}.")
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                navigationInProgress = false
                navigationFailed = true
                cancelProbeWait()
                setImportEnabled(false)
                progressBar.visibility = View.GONE
                val safe = CrestAccessDiagnostics.redactSecrets(description)
                showStatus("Page failed to load${if (safe.isBlank()) "" else ": $safe"}.")
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Never proceed past certificate errors.
                handler?.cancel()
                navigationInProgress = false
                navigationFailed = true
                cancelProbeWait()
                setImportEnabled(false)
                progressBar.visibility = View.GONE
                showStatus("Blocked: the page presented an invalid SSL certificate.")
            }
        }

        val backButton = Button(ctx).apply {
            text = "Back"
            setOnClickListener {
                if (web.canGoBack()) web.goBack() else showStatus("No earlier page in history.")
            }
        }
        val reloadButton = Button(ctx).apply {
            text = "Reload"
            setOnClickListener { web.reload() }
        }
        val closeButton = Button(ctx).apply {
            text = "Close"
            setOnClickListener { dismissAllowingStateLoss() }
        }

        val historyRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(backButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(reloadButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val importRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(importButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
            addView(closeButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        container.addView(titleText)
        container.addView(urlText)
        container.addView(progressBar)
        container.addView(web)
        container.addView(historyRow)
        container.addView(importRow)
        container.addView(statusText)

        val restoredUrl = savedInstanceState?.getString(STATE_CURRENT_URL)
        val initialUrl = when {
            CrestImportedPages.isAllowedUrl(restoredUrl) -> restoredUrl!!
            CrestImportedPages.isAllowedUrl(lastVisitedUrl) -> lastVisitedUrl!!
            else -> ImportedPagesStore.SITE_HOME_URL
        }
        progressBar.progress = 0
        progressBar.visibility = View.VISIBLE
        web.loadUrl(initialUrl)

        return AlertDialog.Builder(ctx)
            .setView(container)
            .setOnDismissListener { cleanupWebView() }
            .create()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(
            STATE_CURRENT_URL,
            webView?.url?.takeIf { CrestImportedPages.isAllowedUrl(it) }
        )
        super.onSaveInstanceState(outState)
    }

    override fun onDismiss(dialog: DialogInterface) {
        cleanupWebView()
        onDialogDismissed?.invoke()
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        cleanupWebView()
        super.onDestroyView()
    }

    private fun cleanupWebView() {
        probeWaiter?.cancel()
        probeWaiter = null
        val view = webView ?: return
        webView = null
        try {
            view.stopLoading()
            view.webChromeClient = null
            view.webViewClient = WebViewClient()
            (view.parent as? ViewGroup)?.removeView(view)
            view.removeAllViews()
            view.destroy()
        } catch (_: Throwable) {
            // Best-effort cleanup; nothing else to release.
        }
    }

    /**
     * Polls the structured probe script on the main thread until the page is ready,
     * the URL becomes invalid, or [maxWaitMs] elapses. Every callback is ignored after
     * [cancel], so dismissed dialogs and stale imports never touch the store.
     */
    private class ProbeWaiter(
        private val webView: WebView,
        private val onReady: (WebViewPageProbe) -> Unit,
        private val onInvalidUrl: (WebViewPageProbe) -> Unit,
        private val onUnfinished: (WebViewPageProbe?) -> Unit,
        private val maxWaitMs: Long = CrestImportReadiness.MAX_RENDER_WAIT_MS,
        private val pollIntervalMs: Long = CrestImportReadiness.POLL_INTERVAL_MS,
        private val clock: () -> Long = { SystemClock.uptimeMillis() }
    ) {
        private val handler = Handler(Looper.getMainLooper())
        private var stopped = false
        private var deadline = 0L
        private var latest: WebViewPageProbe? = null

        fun start() {
            stopped = false
            latest = null
            deadline = clock() + maxWaitMs
            scheduleNext(0L)
        }

        private fun scheduleNext(delayMs: Long) {
            if (stopped) return
            handler.postDelayed({
                if (stopped) return@postDelayed
                try {
                    webView.evaluateJavascript(
                        CrestImportReadiness.PROBE_SCRIPT,
                        ValueCallback { raw ->
                            if (stopped) return@ValueCallback
                            val probe = CrestJavascriptResult.decodeProbe(raw)
                            latest = probe
                            when (CrestImportReadiness.check(probe)) {
                                CrestImportReadiness.Readiness.READY -> {
                                    stopped = true
                                    probe?.let(onReady)
                                }
                                CrestImportReadiness.Readiness.INVALID_URL -> {
                                    stopped = true
                                    probe?.let(onInvalidUrl)
                                }
                                CrestImportReadiness.Readiness.WAIT -> {
                                    if (clock() >= deadline) {
                                        stopped = true
                                        onUnfinished(probe)
                                    } else {
                                        scheduleNext(pollIntervalMs)
                                    }
                                }
                            }
                        }
                    )
                } catch (_: Throwable) {
                    if (clock() >= deadline) {
                        stopped = true
                        onUnfinished(latest)
                    } else {
                        scheduleNext(pollIntervalMs)
                    }
                }
            }, delayMs)
        }

        fun cancel() {
            stopped = true
            handler.removeCallbacksAndMessages(null)
        }
    }

    companion object {
        const val TAG = "CrestWebsiteWebViewDialog"
        private const val STATE_CURRENT_URL = "crest_website_current_url"

        /** Last allowed page visited in this process, reused when reopening the browser. */
        @Volatile
        private var lastVisitedUrl: String? = null

        /**
         * Points the currently shown browser (if any) at fresh callbacks so a recreated
         * Settings sheet still refreshes after imports or dismissal.
         */
        fun attachCallbacks(
            existing: CrestWebsiteWebViewDialog,
            onChanged: () -> Unit
        ) {
            existing.onSnapshotChanged = onChanged
            existing.onDialogDismissed = onChanged
        }
    }
}
