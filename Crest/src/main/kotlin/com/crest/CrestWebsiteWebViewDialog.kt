package com.crest

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.http.SslError
import android.os.Bundle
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
 * Pure helper for decoding the JSON-encoded string returned by
 * [WebView.evaluateJavascript]. Kept Android-free so it can be unit-tested.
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
}

/**
 * Visible UncutMaza browser for manual Cloudflare verification and browsing.
 *
 * The user completes verification manually, navigates the site, and presses
 * "Import Current Page". Only then is the rendered `document.documentElement.outerHTML`
 * read via `evaluateJavascript`, validated against the UncutMaza HTTPS origin, and saved
 * as a page snapshot for Crest's existing parser.
 *
 * This dialog never reads or exports cookies, never touches `cf_clearance`, never
 * automates CAPTCHA/Turnstile interaction, and never injects scripts other than the
 * on-demand HTML read triggered by the Import button.
 */
class CrestWebsiteWebViewDialog : AppCompatDialogFragment() {
    private var webView: WebView? = null

    /** Invoked on the main thread after a snapshot is saved, so Settings can refresh. */
    var onSnapshotChanged: (() -> Unit)? = null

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
            isIndeterminate = true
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

        fun allowNavigation(rawUrl: String?): Boolean {
            if (CrestImportedPages.isAllowedUrl(rawUrl)) return true
            showStatus("Blocked navigation: only https://uncutmaza.cc pages are allowed in this browser.")
            return false
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                val safeTitle = title?.trim().orEmpty()
                titleText.text = safeTitle.ifEmpty { "UncutMaza" }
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
                progressBar.visibility = View.VISIBLE
                urlText.text = CrestAccessDiagnostics.redactSecrets(url.orEmpty())
                showStatus("Loading…")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progressBar.visibility = View.GONE
                val safeTitle = view?.title?.trim().orEmpty()
                titleText.text = safeTitle.ifEmpty { "UncutMaza" }
                urlText.text = CrestAccessDiagnostics.redactSecrets(url.orEmpty())
                showStatus("Page loaded. Press Import Current Page to save this exact URL for Crest.")
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    progressBar.visibility = View.GONE
                    val description = CrestAccessDiagnostics.redactSecrets(error?.description?.toString())
                    showStatus("Page failed to load${if (description.isBlank()) "" else ": $description"}.")
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                progressBar.visibility = View.GONE
                val safe = CrestAccessDiagnostics.redactSecrets(description)
                showStatus("Page failed to load${if (safe.isBlank()) "" else ": $safe"}.")
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Never proceed past certificate errors.
                handler?.cancel()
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
        val importButton = Button(ctx).apply {
            text = "Import Current Page"
        }
        importButton.setOnClickListener {
                val currentUrl = web.url
                if (!CrestImportedPages.isAllowedUrl(currentUrl)) {
                    showStatus("Import failed: the current page is not an UncutMaza HTTPS page.")
                    return@setOnClickListener
                }

                importButton.isEnabled = false
                showStatus("Reading rendered page…")
                val script = "(function(){try{return document.documentElement" +
                    "?document.documentElement.outerHTML:'';}catch(e){return '';}})()"
                try {
                    web.evaluateJavascript(script, ValueCallback<String> { raw ->
                        if (dialog?.isShowing != true) return@ValueCallback
                        importButton.isEnabled = true
                        val html = CrestJavascriptResult.decodeString(raw)
                        if (html.isNullOrBlank()) {
                            showStatus("Import failed: the rendered page HTML was empty or unavailable. Wait for the page to load and try again.")
                            Toast.makeText(ctx.applicationContext, "Import failed: empty page", Toast.LENGTH_SHORT).show()
                            return@ValueCallback
                        }
                        when (val outcome = CrestImportedPages.save(currentUrl, html)) {
                            is ImportSaveResult.Success -> {
                                val snapshot = outcome.snapshot
                                val type = snapshot.pageType?.displayName ?: "Unidentified page"
                                showStatus(
                                    "Imported ${CrestAccessDiagnostics.redactSecrets(snapshot.url)} " +
                                        "($type, ${snapshot.html.length} chars). " +
                                        "You can refresh this snapshot by importing the same URL again."
                                )
                                onSnapshotChanged?.invoke()
                                Toast.makeText(ctx.applicationContext, "Page imported", Toast.LENGTH_SHORT).show()
                            }

                            is ImportSaveResult.Rejected -> {
                                showStatus("Import failed: ${outcome.message}")
                                Toast.makeText(ctx.applicationContext, "Import failed", Toast.LENGTH_SHORT).show()
                            }
                        }
                    })
                } catch (t: Throwable) {
                    importButton.isEnabled = true
                    val reason = CrestAccessDiagnostics.redactSecrets(t.message)
                        .ifBlank { t.javaClass.simpleName }
                    showStatus("Import failed: $reason")
                }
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
        val initialUrl = if (CrestImportedPages.isAllowedUrl(restoredUrl)) {
            restoredUrl!!
        } else {
            ImportedPagesStore.SITE_HOME_URL
        }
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
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        cleanupWebView()
        super.onDestroyView()
    }

    private fun cleanupWebView() {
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

    companion object {
        private const val STATE_CURRENT_URL = "crest_website_current_url"
    }
}
