package com.crest

import android.annotation.SuppressLint
import android.app.Activity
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
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import com.fasterxml.jackson.databind.ObjectMapper
import org.jsoup.Jsoup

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
    val bodyTextSample: String,
    val challengeDetected: Boolean = false,
    val linkedCardCandidates: Int = 0,
    val listingHeading: Boolean = false,
    val loopVideoCards: Int = 0
) {
    val isComplete: Boolean get() = readyState.equals("complete", ignoreCase = true)
    val isInteractive: Boolean get() = readyState.equals("interactive", ignoreCase = true)

    /**
     * Uncutmaza listing-card count when present, otherwise the primary `a[data-title]`
     * count, otherwise the structural linked-card count.
     */
    val effectiveCardCount: Int
        get() = when {
            loopVideoCards > 0 -> loopVideoCards
            cardCount > 0 -> cardCount
            else -> linkedCardCandidates
        }

    val hasMeaningfulContent: Boolean
        get() = loopVideoCards > 0 || cardCount > 0 || linkedCardCandidates > 0 ||
            hasDetailTitle || videoCount > 0 || bodyTextLength > 0
}

/**
 * Lightweight readiness observation used while polling on Import. It never serializes
 * page HTML; the full document is read at most once when the import is actually saved.
 */
data class WebViewReadiness(
    val url: String,
    val title: String,
    val readyState: String,
    val bodyTextLength: Int,
    val cardCount: Int,
    val hasDetailTitle: Boolean,
    val videoCount: Int,
    val bodyTextSample: String,
    val challengeDetected: Boolean = false,
    val linkedCardCandidates: Int = 0,
    val listingHeading: Boolean = false,
    val loopVideoCards: Int = 0
) {
    val isComplete: Boolean get() = readyState.equals("complete", ignoreCase = true)
    val isInteractive: Boolean get() = readyState.equals("interactive", ignoreCase = true)

    /**
     * Uncutmaza listing-card count when present, otherwise the primary `a[data-title]`
     * count, otherwise the structural linked-card count.
     */
    val effectiveCardCount: Int
        get() = when {
            loopVideoCards > 0 -> loopVideoCards
            cardCount > 0 -> cardCount
            else -> linkedCardCandidates
        }

    val hasStructuralContent: Boolean
        get() = loopVideoCards > 0 || cardCount > 0 || linkedCardCandidates > 0 ||
            hasDetailTitle || videoCount > 0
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
                bodyTextSample = text("bodyTextSample").take(400),
                challengeDetected = flag("challengeDetected"),
                linkedCardCandidates = number("linkedCardCandidates"),
                listingHeading = flag("listingHeading"),
                loopVideoCards = number("loopVideoCards")
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decodes the lightweight snapshot returned by [CrestImportReadiness.READINESS_SCRIPT].
     * Decoded exactly once; rejects null/error output, JSON string literals, and non-objects.
     */
    fun decodeReadiness(raw: String?): WebViewReadiness? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return try {
            val node = mapper.readTree(trimmed)
            if (node == null || !node.isObject) return null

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

            WebViewReadiness(
                url = text("url"),
                title = text("title"),
                readyState = text("readyState"),
                bodyTextLength = number("bodyTextLength"),
                cardCount = number("cardCount"),
                hasDetailTitle = flag("hasDetailTitle"),
                videoCount = number("videoCount"),
                bodyTextSample = text("bodyTextSample").take(400),
                challengeDetected = flag("challengeDetected"),
                linkedCardCandidates = number("linkedCardCandidates"),
                listingHeading = flag("listingHeading"),
                loopVideoCards = number("loopVideoCards")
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
     * Shared non-serializing JS helpers used by the readiness and capture scripts to count
     * genuine linked thumbnail cards and recognize a listing heading. They mirror the
     * structural fallback in [CrestListingCards]; final parsing always uses the Kotlin
     * implementation on the captured HTML. They never read cookies, storage, or credentials.
     */
    const val LISTING_CARD_JS: String =
        "var cls=function(e){try{return e&&e.className&&typeof e.className==='string'?e.className.trim().slice(0,120):'';}catch(x){return '';}};" +
            "var excludedCard=function(el){var p=el;while(p&&p.nodeType===1){var tag=String(p.tagName||'').toLowerCase();if(tag==='nav'||tag==='header'||tag==='footer'||tag==='aside')return true;var c=(cls(p)+' '+String(p.id||'')).toLowerCase();if(/(^|[^a-z])(nav|menu|logo|brand|footer|header|sidebar|widget|advert|sponsor|social|share|breadcrumb|pagination|pager|consent)([^a-z]|${'$'})/.test(c))return true;p=p.parentElement;}return false;};" +
            "var goodImg=function(el){var imgs=el.querySelectorAll('img');var at=['data-lazy-src','data-src','src'];for(var i=0;i<imgs.length&&i<8;i++){var im=imgs[i];for(var j=0;j<at.length;j++){var s=String(im.getAttribute(at[j])||'').trim();if(!s||/^data:/i.test(s)||/^about:/i.test(s)||/\\.svg([?#]|${'$'})/i.test(s))continue;if(/^https?:\\/\\//i.test(s)||s.charAt(0)==='/'||s.indexOf('//')===0)return true;}}return false;};" +
            "var detailLike=function(h){var u;try{u=new URL(h,location.href);}catch(e){return false;}if(u.protocol!=='https:')return false;var host=u.hostname.toLowerCase().replace(/^www\\./,'');if(host!=='uncutmaza.cc')return false;var p=u.pathname||'/';if(p==='/'||p==='')return false;if(/^\\/(category|tag|author|page|feed|search|wp-|wp-content|wp-json|login|register|account|contact|privacy|dmca|about|terms|disclaimer)(\\/|${'$'})/i.test(p))return false;if(/\\.(jpg|jpeg|png|gif|webp|svg|css|js|zip|rar|pdf)${'$'}/i.test(p))return false;if(/[?&]s=/.test(u.search||''))return false;if(/\\/page\\/\\d+\\/?${'$'}/i.test(p))return false;return true;};" +
            "var usableTitle=function(a){var t=String(a.getAttribute('data-title')||a.getAttribute('title')||a.getAttribute('aria-label')||'').trim();var gen=/^(hd|4k|1080p|720p|480p|360p|logo|avatar|image|img|thumbnail|thumb|untitled|no image|banner)${'$'}/i;if(t.length<2||gen.test(t))t='';if(!t){var im=a.querySelector('img[alt]');if(im){var alt=String(im.getAttribute('alt')||'').trim();if(alt.length>=2&&!gen.test(alt))t=alt;}}if(!t)t=String(a.innerText||a.textContent||'').replace(/\\s+/g,' ').trim().slice(0,120);return t.length>=2;};" +
            "var linkedCardCount=function(d){var anchors=d.querySelectorAll('a[href]');var n=0;var seen={};for(var i=0;i<anchors.length&&i<300;i++){var a=anchors[i];if(excludedCard(a))continue;var h=String(a.getAttribute('href')||'').trim();if(!h||h==='#'||/^(javascript:|mailto:|tel:|data:|about:)/i.test(h))continue;if(!detailLike(h))continue;var key;try{key=new URL(h,location.href).href.split('#')[0];}catch(e){continue;}if(seen[key])continue;var ok=goodImg(a);if(!ok){var p=a.parentElement;var hops=0;while(p&&hops<3){var tg=String(p.tagName||'').toLowerCase();if(tg==='body'||tg==='main')break;var pi=p.querySelectorAll('img');if(pi.length>0&&pi.length<=2&&goodImg(p)){ok=true;break;}p=p.parentElement;hops++;}}if(!ok)continue;if(!usableTitle(a))continue;seen[key]=1;n++;}return n;};" +
            "var hasListingHeading=function(d){try{var hs=d.querySelectorAll('h1,h2,h3,h4,h5,h6,[class*=\"title\"],[class*=\"heading\"]');for(var i=0;i<hs.length&&i<200;i++){var s=String(hs[i].textContent||'').replace(/\\s+/g,' ').trim().toLowerCase();if(/(latest|new|recent)\\s+(video|movie|upload|release)s?/.test(s))return true;}}catch(e){}return false;};"

    /**
     * Probe script evaluated only after the user presses Import Current Page. It returns
     * a structured snapshot of the rendered document; no cookies, localStorage, or
     * credentials are accessed.
     */
    const val PROBE_SCRIPT =
        "(function(){try{" +
            "var d=document;var r=d.documentElement;" +
            "var t=d.body?(d.body.innerText||d.body.textContent||''):'';" +
            "var title=String(d.title||'');" +
            "var body=t.replace(/\\s+/g,' ');" +
            "var lt=title.toLowerCase();var lb=body.toLowerCase();" +
            "var challenge=lt.indexOf('just a moment')>=0||lt.indexOf('attention required')>=0||" +
            "lb.indexOf('enable javascript and coo'+'kies to continue')>=0||" +
            "lb.indexOf('checking your browser before accessing')>=0||" +
            "!!d.querySelector('#challenge-form,#cf-challenge-running,#challenge-error-text,.cf-browser-verification');" +
            LISTING_CARD_JS +
            "return {" +
            "url:String(location.href||'')," +
            "title:title," +
            "readyState:String(d.readyState||'')," +
            "html:r?String(r.outerHTML||''):''," +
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
     * Lightweight readiness script used only after the user presses Import Current Page.
     * It reports URL/readyState/content markers without touching `outerHTML`, cookies, or
     * storage, so repeated polling never serializes the full document.
     */
    const val READINESS_SCRIPT =
        "(function(){try{" +
            "var d=document;" +
            "var t=d.body?(d.body.innerText||d.body.textContent||''):'';" +
            "var title=String(d.title||'');" +
            "var body=t.replace(/\\s+/g,' ');" +
            "var lt=title.toLowerCase();var lb=body.toLowerCase();" +
            "var challenge=lt.indexOf('just a moment')>=0||lt.indexOf('attention required')>=0||" +
            "lb.indexOf('enable javascript and coo'+'kies to continue')>=0||" +
            "lb.indexOf('checking your browser before accessing')>=0||" +
            "!!d.querySelector('#challenge-form,#cf-challenge-running,#challenge-error-text,.cf-browser-verification');" +
            LISTING_CARD_JS +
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
     * Checks the lightweight observation without serializing HTML. Structural content
     * (listing cards, detail title, video elements, or no-results text) is accepted as
     * soon as the DOM is `interactive`, so imports do not wait for every thumbnail, ad,
     * or third-party resource before reading a structurally valid page.
     */
    fun checkLightweight(snapshot: WebViewReadiness?): Readiness {
        if (snapshot == null) return Readiness.WAIT
        if (snapshot.url.isNotBlank() && ImportedPagesStore.canonicalize(snapshot.url) == null) {
            return Readiness.INVALID_URL
        }
        if (ImportedPagesStore.canonicalize(snapshot.url) == null) return Readiness.INVALID_URL
        val structurallyReady = isStructurallyReady(snapshot) ||
            ImportedPagesStore.looksLikeNoResultsText(snapshot.bodyTextSample)
        if (!structurallyReady) return Readiness.WAIT
        return if (snapshot.isComplete || snapshot.isInteractive) Readiness.READY else Readiness.WAIT
    }

    /**
     * Structural readiness shared by all readiness checks. `a[data-title]` cards, a detail
     * title, or video elements count directly. Structural linked-thumbnail candidates are
     * accepted only when accompanied by a recognizable listing heading on the canonical
     * root homepage; a visible heading alone is never sufficient.
     */
    private fun isStructurallyReady(snapshot: WebViewReadiness): Boolean {
        if (snapshot.loopVideoCards > 0) return true
        if (snapshot.cardCount > 0) return true
        if (snapshot.hasDetailTitle || snapshot.videoCount > 0) return true
        if (snapshot.linkedCardCandidates > 0) {
            val isRootHome = ImportedPagesStore.canonicalize(snapshot.url) ==
                ImportedPagesStore.SITE_HOME_URL
            if (!isRootHome || snapshot.listingHeading) return true
        }
        return false
    }

    private fun isStructurallyReady(probe: WebViewPageProbe): Boolean {
        if (probe.loopVideoCards > 0) return true
        if (probe.cardCount > 0) return true
        if (probe.hasDetailTitle || probe.videoCount > 0) return true
        if (probe.linkedCardCandidates > 0) {
            val isRootHome = ImportedPagesStore.canonicalize(probe.url) ==
                ImportedPagesStore.SITE_HOME_URL
            if (!isRootHome || probe.listingHeading) return true
        }
        return false
    }

    /**
     * Final check on the full probe taken once on Import. Like [isReadyForImport] it
     * requires an allowed origin, non-empty non-skeleton HTML, and structural content,
     * but accepts an `interactive` document so slow images/ads cannot block a valid import.
     */
    fun isReadyForImportIncludingEarly(probe: WebViewPageProbe?): Boolean {
        if (probe == null) return false
        if (ImportedPagesStore.canonicalize(probe.url) == null) return false
        if (probe.html.isBlank()) return false
        if (ImportedPagesStore.isEmptyDocumentSkeleton(probe.html)) return false
        val structurallyReady = isStructurallyReady(probe) ||
            ImportedPagesStore.looksLikeNoResultsText(probe.bodyTextSample)
        if (!structurallyReady) return false
        return probe.readyState.equals("complete", ignoreCase = true) ||
            probe.readyState.equals("interactive", ignoreCase = true)
    }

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
        if (isStructurallyReady(probe)) return true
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
 * The dialog appears immediately and renders progressively; once the page is visible,
 * Import Current Page is available. On click, readiness is polled with a lightweight
 * script (no HTML serialization) for up to [CrestImportReadiness.MAX_RENDER_WAIT_MS].
 * Structurally valid interactive content such as `a[data-title]` cards or
 * `h1.entry-title` is accepted without waiting for all thumbnails/ads, and the full
 * `outerHTML` probe runs at most once per explicit import. It never imports the initial
 * empty document or `about:blank`.
 *
 * This dialog never reads or exports cookies, never touches `cf_clearance`, never
 * automates CAPTCHA/Turnstile interaction, and never injects scripts other than the
 * on-demand probe triggered by the Import button.
 */
class CrestWebsiteWebViewDialog : AppCompatDialogFragment() {
    private var webView: WebView? = null
    private var probeWaiter: ImportProbeWaiter? = null
    private var ticker: LoadingTicker? = null
    private var timing: CrestWebViewTiming? = null
    private var attachedActivity: Activity? = null
    private var navigationInProgress = false
    private var navigationFailed = false
    private var contentCommitted = false
    private var importRunId = 0
    private var lastProgress = 0
    private var loadingDetail: String? = null
    /** Set when Settings asks an already-created dialog to open the homepage after init. */
    private var requestedInitialUrlOverride: String? = null
    private var autoWatcher: AutoHomepageWatcher? = null
    private var lastAutoState: HomepageAutoImportState? = null

    private lateinit var titleText: TextView
    private lateinit var urlText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var webSlot: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var importButton: Button

    /** Invoked on the main thread after a snapshot is saved, so Settings can refresh. */
    var onSnapshotChanged: (() -> Unit)? = null

    /** Invoked on the main thread when the browser dialog is dismissed. */
    var onDialogDismissed: (() -> Unit)? = null

    @SuppressLint("SetTextI18n")
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val activity = requireActivity()
        attachedActivity = activity
        // Ensure storage is ready even if the settings screen was opened first.
        CrestSettings.init(ctx)
        CrestImportedPages.init(ctx)

        timing = CrestWebViewTiming()
        navigationInProgress = false
        navigationFailed = false
        contentCommitted = false
        lastProgress = 0
        loadingDetail = null
        probeWaiter = null
        ticker = null
        webView = null
        autoWatcher = null
        lastAutoState = null

        val pad = (12 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        titleText = TextView(ctx).apply {
            text = "UncutMaza"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        urlText = TextView(ctx).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, 2, 0, 4)
        }
        progressBar = ProgressBar(
            ctx,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            isIndeterminate = false
            max = 100
            visibility = View.GONE
        }
        webSlot = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.52f).toInt()
            )
        }
        statusText = TextView(ctx).apply {
            textSize = 12f
            setPadding(0, pad / 2, 0, 0)
        }
        importButton = Button(ctx).apply { text = "Import Current Page" }
        setImportEnabled(false)

        val backButton = Button(ctx).apply {
            text = "Back"
            setOnClickListener { onBackClicked() }
        }
        val reloadButton = Button(ctx).apply {
            text = "Reload"
            setOnClickListener { onReloadClicked() }
        }
        val closeButton = Button(ctx).apply {
            text = "Close"
            setOnClickListener { dismissAllowingStateLoss() }
        }
        importButton.setOnClickListener { onImportClicked() }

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
        container.addView(webSlot)
        container.addView(historyRow)
        container.addView(importRow)
        container.addView(statusText)

        // The state is shown immediately; the WebView itself is acquired after the dialog
        // is attached and drawn, so opening never waits on WebView construction/navigation.
        showStatus(CrestBrowserStatus.line(currentTiming().state, currentTiming().elapsedLoadingMs()))
        startTicker()

        val restoredUrl = savedInstanceState?.getString(STATE_CURRENT_URL)
        val dialog = AlertDialog.Builder(ctx)
            .setView(container)
            .setOnDismissListener { cleanupForReuse() }
            .create()
        // Give the dialog window a chance to draw its "Initializing browser" state before
        // constructing the WebView, then initialize lazily on the main thread.
        container.postDelayed({
            if (dialog.isShowing && webView == null && attachedActivity != null) {
                val requestedUrl = (requestedInitialUrlOverride
                    ?: arguments?.getString(ARG_INITIAL_URL))
                    ?.takeIf { CrestImportedPages.isAllowedUrl(it) }
                initializeWebView(restoredUrl, requestedUrl)
            }
        }, INITIAL_RENDER_DELAY_MS)
        return dialog
    }

    private fun currentTiming(): CrestWebViewTiming = timing ?: CrestWebViewTiming().also { timing = it }

    private fun setImportEnabled(enabled: Boolean) {
        if (!::importButton.isInitialized) return
        importButton.isEnabled = enabled
        importButton.alpha = if (enabled) 1f else 0.5f
    }

    private fun showStatus(message: String) {
        if (::statusText.isInitialized) statusText.text = message
    }

    private fun refreshStateStatus(detail: String? = loadingDetail) {
        // Automatic-homepage states take precedence once the page is visible; navigation
        // start clears lastAutoState before lifecycle loading messages are shown again.
        if (lastAutoState != null) return
        showStatus(CrestBrowserStatus.line(currentTiming().state, currentTiming().elapsedLoadingMs(), detail))
    }

    private fun logTiming(label: String) {
        val diagnostics = currentTiming().diagnostics()
        lastTimingDiagnostics = diagnostics
        try {
            Log.i("CrestWebView", "$label | $diagnostics")
        } catch (_: Throwable) {
            // Logging is best-effort only; diagnostics remain available statically.
        }
    }

    private fun startTicker() {
        stopTicker()
        val newTicker = LoadingTicker(500L) {
            if (dialog?.isShowing != true) return@LoadingTicker
            if (webView == null || navigationInProgress) refreshStateStatus()
        }
        ticker = newTicker
        newTicker.start()
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun cancelProbeWait() {
        probeWaiter?.cancel()
        probeWaiter = null
        importRunId++
    }

    private fun stopAutoWatcher() {
        autoWatcher?.stop()
        autoWatcher = null
        lastAutoState = null
    }

    private fun showAutoState(
        state: HomepageAutoImportState,
        cardCount: Int? = null,
        detail: String? = null
    ) {
        if (dialog?.isShowing != true) return
        lastAutoState = state
        showStatus(CrestHomepageAutoImport.statusText(state, cardCount, detail))
    }

    /**
     * Starts continuous lightweight observation of the visible page without reloading.
     * The watcher is Android-main-thread polling only; full HTML is serialized at most once
     * after a stable homepage listing is confirmed.
     */
    private fun startAutoWatcherIfEnabled(web: WebView) {
        if (!CrestSettings.isAutoImportHomepageEnabled()) return
        if (navigationFailed) return
        if (autoWatcher != null || webView !== web) return
        val watcher = AutoHomepageWatcher(
            webView = web,
            isEnabled = { CrestSettings.isAutoImportHomepageEnabled() },
            onDecision = { decision ->
                if (dialog?.isShowing == true && webView === web) {
                    showAutoState(decision.state, decision.cardCount)
                }
            },
            onCaptureStart = { cardCount ->
                if (dialog?.isShowing == true && webView === web) {
                    showAutoState(
                        HomepageAutoImportState.IMPORTING_HOMEPAGE,
                        cardCount,
                        "$cardCount video cards detected."
                    )
                }
            },
            onCapture = { probe ->
                if (dialog?.isShowing == true && webView === web) {
                    handleAutoCapture(probe)
                }
            },
            onCaptureError = { reason ->
                if (dialog?.isShowing == true && webView === web) {
                    autoWatcher = null
                    showAutoState(HomepageAutoImportState.IMPORT_FAILED, detail = reason)
                } else {
                    autoWatcher = null
                }
            }
        )
        autoWatcher = watcher
        watcher.start()
    }

    private fun handleAutoCapture(probe: WebViewPageProbe) {
        val check = CrestHomepageAutoImport.checkCapturedHomepage(probe)
        when (check) {
            is HomepageCaptureCheck.Rejected -> {
                stopAutoWatcher()
                showAutoState(check.state, detail = check.reason)
                logTiming("automatic homepage capture rejected")
            }
            is HomepageCaptureCheck.Accepted -> {
                when (val outcome = CrestImportedPages.save(check.url, check.html)) {
                    is ImportSaveResult.Rejected -> {
                        stopAutoWatcher()
                        showAutoState(
                            HomepageAutoImportState.IMPORT_FAILED,
                            detail = outcome.message
                        )
                        logTiming("automatic homepage import rejected")
                    }
                    is ImportSaveResult.Success -> {
                        val snapshot = outcome.snapshot
                        // The watcher already stopped itself after the single capture.
                        autoWatcher = null
                        val refreshLine = refreshCloudStreamIfNeeded(snapshot, outcome.changed)
                        lastAutoState = HomepageAutoImportState.HOMEPAGE_IMPORTED
                        showStatus(buildString {
                            append(CrestHomepageAutoImport.successMessage(snapshot.cardCount))
                            if (!refreshLine.isNullOrBlank()) {
                                append('\n')
                                append(refreshLine)
                            }
                        })
                        val ctx = context?.applicationContext
                        if (ctx != null) {
                            Toast.makeText(ctx, "Homepage imported", Toast.LENGTH_SHORT).show()
                        }
                        onSnapshotChanged?.invoke()
                        logTiming("automatic homepage import finished")
                    }
                }
            }
        }
    }

    /**
     * Invokes CloudStream's host refresh only for a changed, persisted root-homepage
     * snapshot. Returns an optional status line (unchanged note or safe fallback message).
     */
    private fun refreshCloudStreamIfNeeded(
        snapshot: ImportedPageSnapshot,
        changed: Boolean
    ): String? {
        return when (
            CrestHomepageAutoImport.refreshHomeAfterImport(snapshot, changed) {
                CrestCloudStreamRefresh.requestHomeReload()
            }
        ) {
            HomepageRefreshOutcome.REFRESHED -> null
            HomepageRefreshOutcome.SKIPPED_UNCHANGED ->
                "Homepage unchanged — the existing snapshot was kept and CloudStream refresh was skipped."
            HomepageRefreshOutcome.UNAVAILABLE ->
                CrestHomepageAutoImport.REFRESH_FALLBACK_MESSAGE
            HomepageRefreshOutcome.NOT_HOMEPAGE -> null
        }
    }

    private fun allowNavigation(rawUrl: String?): Boolean {
        if (CrestImportedPages.isAllowedUrl(rawUrl)) return true
        showStatus("Blocked navigation: only https://uncutmaza.cc pages are allowed in this browser.")
        return false
    }

    private fun chooseInitialUrl(restoredUrl: String?, requestedUrl: String? = null): String = when {
        CrestImportedPages.isAllowedUrl(requestedUrl) -> requestedUrl!!
        CrestImportedPages.isAllowedUrl(restoredUrl) -> restoredUrl!!
        CrestImportedPages.isAllowedUrl(lastVisitedUrl) -> lastVisitedUrl!!
        else -> ImportedPagesStore.SITE_HOME_URL
    }

    /**
     * Navigates the currently open browser to the homepage using the same reused WebView
     * (so back history remains available). If the WebView is not initialized yet, the
     * request is remembered and applied when it is lazily created. If the homepage is
     * already shown, nothing is reloaded.
     */
    fun openHomepage() {
        val target = ImportedPagesStore.SITE_HOME_URL
        val web = webView
        if (web == null) {
            requestedInitialUrlOverride = target
            return
        }
        val currentUrl = web.url
        if (ImportedPagesStore.canonicalize(currentUrl) == ImportedPagesStore.canonicalize(target)) {
            if (!navigationInProgress) bindExistingPage(web, currentUrl)
            return
        }
        beginLoading(web, target)
    }

    private fun initializeWebView(restoredUrl: String?, requestedUrl: String? = null) {
        val activity = attachedActivity ?: return
        if (webView != null || activity.isFinishing || activity.isDestroyed) return
        val acquired = CrestWebsiteWebViewManager.obtain(activity)
        if (acquired == null) {
            currentTiming().markFailed()
            stopTicker()
            showStatus(CrestBrowserStatus.line(CrestBrowserState.FAILED, currentTiming().elapsedLoadingMs(), "The screen is closing."))
            logTiming("webview unavailable")
            return
        }
        val web = acquired.webView
        webView = web
        currentTiming().markInitialized(acquired.initDurationMs)
        (web.parent as? ViewGroup)?.removeView(web)
        webSlot.removeAllViews()
        webSlot.addView(
            web,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        attachClients(web)
        val explicitRequestedUrl = requestedUrl?.takeIf { CrestImportedPages.isAllowedUrl(it) }

        if (acquired.created) {
            beginLoading(web, chooseInitialUrl(restoredUrl, explicitRequestedUrl))
            logTiming("webview initialized")
        } else {
            CrestWebsiteWebViewManager.restoreScroll(activity, web)
            val currentUrl = web.url
            val requestedDifferentPage = explicitRequestedUrl != null &&
                ImportedPagesStore.canonicalize(currentUrl) !=
                ImportedPagesStore.canonicalize(explicitRequestedUrl)
            val needsLoad = CrestWebViewReuse.shouldLoadUrl(
                reusedInstance = true,
                currentUrl = currentUrl,
                isAllowedUrl = CrestImportedPages::isAllowedUrl
            )
            if (requestedDifferentPage) {
                // Reuse the same WebView instance (preserving history) and navigate to
                // the explicitly requested homepage.
                beginLoading(web, explicitRequestedUrl)
                logTiming("webview reused for requested homepage")
            } else if (needsLoad) {
                // Reused instance has no allowed page (e.g. after a failed load): load once.
                beginLoading(web, chooseInitialUrl(restoredUrl, explicitRequestedUrl))
                logTiming("webview reused without page")
            } else {
                bindExistingPage(web, currentUrl)
                logTiming("webview reused without reload")
            }
        }
    }

    private fun bindExistingPage(web: WebView, currentUrl: String?) {
        val progress = web.progress
        lastProgress = progress
        titleText.text = web.title?.trim().orEmpty().ifEmpty { "UncutMaza" }
        urlText.text = CrestAccessDiagnostics.redactSecrets(currentUrl.orEmpty())
        val canImport = CrestWebViewReuse.canImportExistingPage(
            currentUrl = currentUrl,
            progress = progress,
            navigationFailed = navigationFailed,
            isAllowedUrl = CrestImportedPages::isAllowedUrl
        )
        if (canImport) {
            navigationInProgress = false
            contentCommitted = true
            progressBar.visibility = View.GONE
            currentTiming().markRestoredPageReady()
            stopTicker()
            setImportEnabled(true)
            if (CrestSettings.isAutoImportHomepageEnabled()) {
                startAutoWatcherIfEnabled(web)
                if (autoWatcher != null) {
                    showAutoState(HomepageAutoImportState.WAITING_FOR_WEBSITE)
                } else {
                    showStatus(
                        CrestBrowserStatus.line(
                            CrestBrowserState.READY,
                            null,
                            "Open page kept — press Import Current Page to import this exact URL."
                        )
                    )
                }
            } else {
                showStatus(
                    CrestBrowserStatus.line(
                        CrestBrowserState.READY,
                        null,
                        "Open page kept — press Import Current Page to import this exact URL."
                    )
                )
            }
        } else {
            // A load was still in progress when the dialog was dismissed; keep the same
            // WebView and let reattached callbacks finish it without reloading.
            navigationInProgress = true
            contentCommitted = false
            progressBar.progress = progress.coerceAtLeast(1)
            progressBar.visibility = View.VISIBLE
            currentTiming().markRendering()
            loadingDetail = "Resuming existing page"
            refreshStateStatus()
            setImportEnabled(false)
            startTicker()
        }
    }

    private fun prepareNavigationUi(url: String?) {
        stopAutoWatcher()
        cancelProbeWait()
        navigationInProgress = true
        navigationFailed = false
        contentCommitted = false
        lastProgress = 0
        loadingDetail = null
        setImportEnabled(false)
        if (::progressBar.isInitialized) {
            progressBar.progress = 0
            progressBar.visibility = View.VISIBLE
        }
        if (url != null && ::urlText.isInitialized) {
            urlText.text = CrestAccessDiagnostics.redactSecrets(url)
        }
        refreshStateStatus()
        startTicker()
    }

    private fun beginLoading(web: WebView, url: String) {
        currentTiming().markNavigationStarted()
        prepareNavigationUi(url)
        web.loadUrl(url)
    }

    private fun onBackClicked() {
        val web = webView
        if (web == null) {
            showStatus("Initializing browser…")
            return
        }
        if (web.canGoBack()) web.goBack() else showStatus("No earlier page in history.")
    }

    private fun onReloadClicked() {
        val web = webView
        if (web == null) {
            showStatus("Initializing browser…")
            return
        }
        // Explicit Reload is the only user action that forces a reload of a usable page.
        currentTiming().markNavigationStarted()
        prepareNavigationUi(web.url)
        web.reload()
    }

    private fun onImportClicked() {
        val ctx = requireContext()
        val web = webView
        if (web == null) {
            showStatus("Initializing browser…")
            return
        }
        if (navigationFailed) {
            showStatus("Import failed: the page did not load successfully. Reload it, then try again.")
            return
        }
        if (navigationInProgress && !contentCommitted) {
            showStatus("The page is still loading. Wait for the page to become visible, then try importing again.")
            return
        }
        val currentUrl = web.url
        if (!CrestImportedPages.isAllowedUrl(currentUrl)) {
            showStatus("Import failed: the current page is not an UncutMaza HTTPS page.")
            return
        }

        stopAutoWatcher()
        cancelProbeWait()
        setImportEnabled(false)
        showStatus("Checking that the page has finished rendering…")
        val runId = importRunId
        val waiter = ImportProbeWaiter(
            webView = web,
            onReady = { probe, diagnostics ->
                if (runId == importRunId && dialog?.isShowing == true) {
                    currentTiming().markImportReady()
                    saveProbeAndReport(probe, diagnostics)
                }
            },
            onInvalidUrl = {
                if (runId == importRunId && dialog?.isShowing == true) {
                    setImportEnabled(true)
                    showStatus("Import failed: the current page is not an UncutMaza HTTPS page.")
                }
            },
            onUnfinished = { probe ->
                if (runId == importRunId && dialog?.isShowing == true) {
                    setImportEnabled(true)
                    if (probe == null) {
                        showStatus(
                            "Import failed: the rendered page could not be read (JavaScript " +
                                "returned no result). Please try again."
                        )
                    } else {
                        showStatus(CrestImportReadiness.RENDERING_MESSAGE)
                        Toast.makeText(
                            ctx.applicationContext,
                            "Page not ready",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            },
            onImportReadiness = {
                if (runId == importRunId) currentTiming().markImportReady()
            },
            onHtmlImportDuration = { durationMs ->
                if (runId == importRunId) currentTiming().markHtmlImportDuration(durationMs)
            }
        )
        probeWaiter = waiter
        waiter.start()
    }

    private fun saveProbeAndReport(
        probe: WebViewPageProbe,
        diagnostics: CrestDomDiagnostics? = null
    ) {
        if (dialog?.isShowing != true) return
        val ctx = requireContext()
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
                val isHomepage = snapshot.url == ImportedPagesStore.SITE_HOME_URL &&
                    snapshot.pageType == ImportedPageType.LISTING
                // Refresh CloudStream only after a persisted, validated listing snapshot
                // (root, registered section, or page/N); detail and search never refresh.
                val refreshLine = if (CrestHomepageAutoImport.isAcceptedHomepageSnapshot(snapshot)) {
                    refreshCloudStreamIfNeeded(snapshot, outcome.changed)
                } else {
                    null
                }
                val headline = when {
                    isHomepage -> buildString {
                        append(CrestHomepageAutoImport.successMessage(snapshot.cardCount))
                        if (!refreshLine.isNullOrBlank()) {
                            append('\n')
                            append(refreshLine)
                        }
                    }
                    snapshot.pageType == ImportedPageType.SEARCH ->
                        "Search results imported successfully — ${snapshot.cardCount} video cards detected."
                    snapshot.pageType == ImportedPageType.LISTING -> buildString {
                        append("Listing page imported successfully — ${snapshot.cardCount} video cards detected.")
                        if (!refreshLine.isNullOrBlank()) {
                            append('\n')
                            append(refreshLine)
                        }
                    }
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
                val validCardCount = try {
                    CrestListingCards.detect(Jsoup.parse(probe.html, currentUrl), currentUrl)
                        .validCardCount
                } catch (_: Throwable) {
                    diagnostics?.listingCandidates ?: 0
                }
                val report = CrestImportDiagnostics.failureReport(
                    diagnostics,
                    validCardCount,
                    outcome.message
                )
                showStatus("Import failed: ${outcome.message}\n\n$report")
                Toast.makeText(ctx.applicationContext, "Import failed", Toast.LENGTH_SHORT).show()
            }
        }
        logTiming("import finished")
    }

    private fun attachClients(web: WebView) {
        web.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (view != null && view !== webView) return
                titleText.text = title?.trim().orEmpty().ifEmpty { "UncutMaza" }
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (view != null && view !== webView) return
                lastProgress = newProgress
                progressBar.progress = newProgress
                if (navigationInProgress) {
                    if (!contentCommitted && newProgress in 1..99) {
                        currentTiming().markRendering()
                        loadingDetail = "Loading $newProgress%"
                    }
                    if (contentCommitted || newProgress >= 100) {
                        progressBar.visibility = View.GONE
                    } else {
                        progressBar.visibility = View.VISIBLE
                    }
                    refreshStateStatus()
                } else if (newProgress >= 100) {
                    progressBar.visibility = View.GONE
                }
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
                if (view != null && view !== webView) return
                val state = currentTiming().state
                if (state == CrestBrowserState.READY ||
                    state == CrestBrowserState.VISIBLE ||
                    state == CrestBrowserState.FAILED
                ) {
                    currentTiming().markNavigationStarted()
                }
                prepareNavigationUi(url)
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (view != null && view !== webView) return
                contentCommitted = true
                loadingDetail = "You can scroll and interact while remaining resources load."
                currentTiming().markFirstVisible()
                progressBar.visibility = View.GONE
                val effectiveUrl = url ?: view?.url
                val visibleWeb = webView
                if (!navigationFailed && CrestImportedPages.isAllowedUrl(effectiveUrl)) {
                    // Structural import can proceed from the visible DOM without waiting
                    // for every image/ad/script to finish loading.
                    setImportEnabled(true)
                    // Start automatic root-homepage observation as soon as the page is
                    // visible so manual verification and slow assets do not block import.
                    if (visibleWeb != null) startAutoWatcherIfEnabled(visibleWeb)
                }
                refreshStateStatus()
                logTiming("first visible content")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (view != null && view !== webView) return
                progressBar.visibility = View.GONE
                navigationInProgress = false
                if (!CrestImportedPages.isAllowedUrl(url)) {
                    cancelProbeWait()
                    setImportEnabled(false)
                    currentTiming().markFailed()
                    stopTicker()
                    showStatus("Blocked navigation: only https://uncutmaza.cc pages are allowed in this browser.")
                    logTiming("blocked navigation")
                    return
                }
                val safeTitle = view?.title?.trim().orEmpty()
                titleText.text = safeTitle.ifEmpty { "UncutMaza" }
                urlText.text = CrestAccessDiagnostics.redactSecrets(url.orEmpty())
                if (navigationFailed) {
                    cancelProbeWait()
                    setImportEnabled(false)
                    stopTicker()
                    showStatus(
                        CrestBrowserStatus.line(
                            CrestBrowserState.FAILED,
                            currentTiming().elapsedLoadingMs(),
                            "Page failed to load. Reload it, then try importing again."
                        )
                    )
                    logTiming("page finished after error")
                    return
                }
                if (probeWaiter == null) setImportEnabled(true)
                if (CrestImportedPages.isAllowedUrl(url)) {
                    // Remember the last page the user actually visited so reopening in a
                    // new Activity resumes there instead of reloading the homepage.
                    lastVisitedUrl = url
                }
                currentTiming().markPageFinished()
                stopTicker()
                loadingDetail = null
                val finishedWeb = webView
                if (CrestSettings.isAutoImportHomepageEnabled() && finishedWeb != null) {
                    if (autoWatcher == null && lastAutoState == null) {
                        startAutoWatcherIfEnabled(finishedWeb)
                        if (autoWatcher != null) {
                            showAutoState(HomepageAutoImportState.WAITING_FOR_WEBSITE)
                        }
                    }
                } else {
                    showStatus(
                        CrestBrowserStatus.line(
                            CrestBrowserState.READY,
                            currentTiming().elapsedLoadingMs(),
                            "Press Import Current Page to import this exact URL into Crest."
                        )
                    )
                }
                logTiming("main frame complete")
            }

            private fun handleMainFrameError(description: String?) {
                navigationInProgress = false
                navigationFailed = true
                stopAutoWatcher()
                cancelProbeWait()
                setImportEnabled(false)
                progressBar.visibility = View.GONE
                currentTiming().markFailed()
                stopTicker()
                logTiming("main frame error")
                val safe = CrestAccessDiagnostics.redactSecrets(description)
                val detail = safe.ifBlank { "The page could not be loaded." }
                showStatus(
                    CrestBrowserStatus.line(
                        CrestBrowserState.FAILED,
                        currentTiming().elapsedLoadingMs(),
                        detail
                    )
                )
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    handleMainFrameError(error?.description?.toString())
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                handleMainFrameError(description)
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Never proceed past certificate errors.
                handler?.cancel()
                navigationInProgress = false
                navigationFailed = true
                stopAutoWatcher()
                cancelProbeWait()
                setImportEnabled(false)
                progressBar.visibility = View.GONE
                currentTiming().markFailed()
                stopTicker()
                showStatus(
                    CrestBrowserStatus.line(
                        CrestBrowserState.FAILED,
                        currentTiming().elapsedLoadingMs(),
                        "Blocked: the page presented an invalid SSL certificate."
                    )
                )
                logTiming("ssl error")
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                val target = view ?: return true
                val activity = attachedActivity
                if (activity != null) CrestWebsiteWebViewManager.invalidate(activity, target)
                if (webView === target) webView = null
                navigationInProgress = false
                navigationFailed = true
                stopAutoWatcher()
                cancelProbeWait()
                setImportEnabled(false)
                progressBar.visibility = View.GONE
                currentTiming().markFailed()
                stopTicker()
                showStatus(
                    CrestBrowserStatus.line(
                        CrestBrowserState.FAILED,
                        currentTiming().elapsedLoadingMs(),
                        "The page renderer stopped. Close and reopen the browser."
                    )
                )
                logTiming("render process gone")
                return true
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(
            STATE_CURRENT_URL,
            webView?.url?.takeIf { CrestImportedPages.isAllowedUrl(it) }
        )
        super.onSaveInstanceState(outState)
    }

    override fun onDismiss(dialog: DialogInterface) {
        cleanupForReuse()
        onDialogDismissed?.invoke()
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        cleanupForReuse()
        super.onDestroyView()
    }

    /**
     * Dismissal detaches the WebView but keeps it alive for the same Activity so reopening
     * preserves URL, history, and scroll position without reloading. On Activity destruction
     * the manager safely destroys it at the lifecycle boundary.
     */
    private fun cleanupForReuse() {
        stopAutoWatcher()
        cancelProbeWait()
        stopTicker()
        val web = webView
        val act = attachedActivity
        webView = null
        attachedActivity = null
        if (web != null && act != null) {
            if (act.isFinishing || act.isDestroyed) {
                CrestWebsiteWebViewManager.releaseActivity(act, destroy = true)
            } else {
                CrestWebsiteWebViewManager.detachForReuse(act, web)
            }
        }
    }

    companion object {
        const val TAG = "CrestWebsiteWebViewDialog"
        const val ARG_INITIAL_URL = "crest_initial_url"
        private const val STATE_CURRENT_URL = "crest_website_current_url"
        private const val INITIAL_RENDER_DELAY_MS = 32L

        /** Creates a browser dialog that opens [initialUrl] (when allowed) on show. */
        fun create(initialUrl: String? = null): CrestWebsiteWebViewDialog {
            return CrestWebsiteWebViewDialog().apply {
                if (initialUrl != null) {
                    arguments = Bundle().apply { putString(ARG_INITIAL_URL, initialUrl) }
                }
            }
        }

        /** Last allowed page visited in this process, reused when reopening in a new Activity. */
        @Volatile
        private var lastVisitedUrl: String? = null

        /** Most recent sanitized timing diagnostics (labels and milliseconds only). */
        @Volatile
        var lastTimingDiagnostics: String? = null
            private set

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

/**
 * Main-thread ticker that refreshes the elapsed loading time without blocking interaction.
 */
private class LoadingTicker(
    private val intervalMs: Long,
    private val onTick: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private val runnable = object : Runnable {
        override fun run() {
            if (!running) return
            onTick()
            if (running) handler.postDelayed(this, intervalMs)
        }
    }

    fun start() {
        cancel()
        running = true
        handler.postDelayed(runnable, intervalMs)
    }

    fun cancel() {
        running = false
        handler.removeCallbacks(runnable)
    }
}

/**
 * On-demand import readiness probe. Polls the lightweight [CrestImportReadiness.READINESS_SCRIPT]
 * (no HTML serialization) on the main thread until structural content is ready, the URL
 * becomes invalid, or the short bounded wait elapses. The full [CrestImportReadiness.PROBE_SCRIPT]
 * is evaluated at most once per Import click to obtain `outerHTML`.
 */
private class ImportProbeWaiter(
    private val webView: WebView,
    private val onReady: (WebViewPageProbe, CrestDomDiagnostics?) -> Unit,
    private val onInvalidUrl: () -> Unit,
    private val onUnfinished: (WebViewPageProbe?) -> Unit,
    private val onImportReadiness: () -> Unit,
    private val onHtmlImportDuration: (Long) -> Unit,
    private val maxWaitMs: Long = CrestImportReadiness.MAX_RENDER_WAIT_MS,
    private val pollIntervalMs: Long = CrestImportReadiness.POLL_INTERVAL_MS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val handler = Handler(Looper.getMainLooper())
    private var stopped = false
    private var cancelled = false
    private var serializeStarted = false
    private var deadline = 0L

    fun start() {
        stopped = false
        cancelled = false
        serializeStarted = false
        deadline = clock() + maxWaitMs
        lightProbe()
    }

    private fun scheduleNext() {
        if (stopped || serializeStarted) return
        handler.postDelayed({
            if (!stopped && !serializeStarted) lightProbe()
        }, pollIntervalMs)
    }

    private fun lightProbe() {
        if (stopped || serializeStarted) return
        try {
            webView.evaluateJavascript(
                CrestImportReadiness.READINESS_SCRIPT,
                ValueCallback { raw ->
                    if (stopped || serializeStarted) return@ValueCallback
                    val snapshot = CrestJavascriptResult.decodeReadiness(raw)
                    when (CrestImportReadiness.checkLightweight(snapshot)) {
                        CrestImportReadiness.Readiness.INVALID_URL -> {
                            stopped = true
                            onInvalidUrl()
                        }
                        CrestImportReadiness.Readiness.READY -> {
                            onImportReadiness()
                            serializeOnce()
                        }
                        CrestImportReadiness.Readiness.WAIT -> {
                            if (clock() >= deadline) serializeOnce() else scheduleNext()
                        }
                    }
                }
            )
        } catch (_: Throwable) {
            if (clock() >= deadline) serializeOnce() else scheduleNext()
        }
    }

    private fun serializeOnce() {
        if (stopped || serializeStarted) return
        serializeStarted = true
        val started = clock()
        try {
            webView.evaluateJavascript(
                CrestImportReadiness.PROBE_SCRIPT,
                ValueCallback { raw ->
                    if (cancelled) return@ValueCallback
                    stopped = true
                    onHtmlImportDuration(clock() - started)
                    val probe = CrestJavascriptResult.decodeProbe(raw)
                    when {
                        probe == null -> onUnfinished(null)
                        CrestImportReadiness.isReadyForImportIncludingEarly(probe) ->
                            deliverWithDiagnostics(probe)
                        CrestImportReadiness.shouldAttemptSaveAfterTimeout(probe) ->
                            deliverWithDiagnostics(probe)
                        else -> onUnfinished(probe)
                    }
                }
            )
        } catch (_: Throwable) {
            stopped = true
            onHtmlImportDuration(clock() - started)
            onUnfinished(null)
        }
    }

    /**
     * Runs the bounded diagnostic DOM probe once on Import and then delivers the full
     * probe alongside the diagnostics. The diagnostic probe never serializes the whole
     * document and never reads cookies, credentials, or storage; if it fails, the import
     * proceeds with null diagnostics.
     */
    private fun deliverWithDiagnostics(probe: WebViewPageProbe) {
        val deliver: (CrestDomDiagnostics?) -> Unit = { diagnostics ->
            if (!cancelled) onReady(probe, diagnostics)
        }
        try {
            webView.evaluateJavascript(
                CrestImportDiagnostics.SCRIPT,
                ValueCallback { raw ->
                    deliver(CrestImportDiagnostics.decode(raw))
                }
            )
        } catch (_: Throwable) {
            deliver(null)
        }
    }

    fun cancel() {
        cancelled = true
        stopped = true
        handler.removeCallbacksAndMessages(null)
    }
}

/**
 * Continuous lightweight observer for automatic root-homepage import. It polls the
 * non-serializing [CrestHomepageAutoImport.READINESS_SCRIPT] until [HomepageAutoImportDetector]
 * confirms a stable listing, then serializes the document exactly once with
 * [CrestHomepageAutoImport.CAPTURE_SCRIPT]. It never reloads, never clicks or solves
 * challenges, never reads cookies/storage, and stops on dismissal or navigation.
 */
private class AutoHomepageWatcher(
    private val webView: WebView,
    private val isEnabled: () -> Boolean,
    private val onDecision: (HomepageAutoImportDecision) -> Unit,
    private val onCaptureStart: (Int) -> Unit,
    private val onCapture: (WebViewPageProbe) -> Unit,
    private val onCaptureError: (String) -> Unit,
    private val pollIntervalMs: Long = AUTO_IMPORT_POLL_INTERVAL_MS
) {
    private val handler = Handler(Looper.getMainLooper())
    private val detector = HomepageAutoImportDetector()
    private var stopped = false
    private var capturing = false

    fun start() {
        stop()
        stopped = false
        capturing = false
        detector.reset()
        schedule(0L)
    }

    fun stop() {
        stopped = true
        capturing = false
        handler.removeCallbacksAndMessages(null)
    }

    private fun schedule(delayMs: Long) {
        if (stopped || capturing) return
        handler.postDelayed({
            if (!stopped && !capturing) probe()
        }, delayMs)
    }

    private fun probe() {
        if (stopped || capturing) return
        if (!isEnabled()) {
            stop()
            return
        }
        try {
            webView.evaluateJavascript(
                CrestHomepageAutoImport.READINESS_SCRIPT,
                ValueCallback { raw ->
                    if (stopped || capturing) return@ValueCallback
                    val snapshot = CrestJavascriptResult.decodeReadiness(raw)
                    val decision = detector.observe(snapshot)
                    onDecision(decision)
                    if (decision.shouldCapture && decision.cardCount != null) {
                        capture(decision.cardCount)
                    } else {
                        schedule(pollIntervalMs)
                    }
                }
            )
        } catch (_: Throwable) {
            schedule(pollIntervalMs)
        }
    }

    private fun capture(cardCount: Int) {
        if (stopped || capturing) return
        capturing = true
        onCaptureStart(cardCount)
        try {
            webView.evaluateJavascript(
                CrestHomepageAutoImport.CAPTURE_SCRIPT,
                ValueCallback { raw ->
                    if (stopped) return@ValueCallback
                    stopped = true
                    val probe = CrestJavascriptResult.decodeProbe(raw)
                    if (probe == null) {
                        onCaptureError(
                            "The homepage HTML could not be read (JavaScript returned no result)."
                        )
                    } else {
                        onCapture(probe)
                    }
                }
            )
        } catch (_: Throwable) {
            stopped = true
            onCaptureError("The homepage HTML could not be read.")
        }
    }

    companion object {
        const val AUTO_IMPORT_POLL_INTERVAL_MS = 700L
    }
}

