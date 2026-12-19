package com.crest

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Pure holder logic for a single reusable instance bound to one Activity identity.
 * Android-free so reuse, invalid-Activity rejection, duplicate-init prevention, and
 * destroy-before-create ordering are covered by deterministic unit tests.
 */
class CrestActivitySlot<T : Any>(
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) {
    data class Acquisition<T : Any>(
        val value: T,
        val created: Boolean,
        val initDurationMs: Long,
        val createdAtMillis: Long,
        val initCount: Int
    )

    private var ownerId: Any? = null
    private var instance: T? = null
    private var lastInitDurationMs: Long = 0L
    private var createdAtMillis: Long = 0L
    private var initCount: Int = 0

    val currentInitCount: Int get() = initCount

    /**
     * Returns the reusable instance for [ownerId] when it is still valid, or creates one.
     * A stale/different owner's instance is destroyed *before* the factory runs, and an
     * invalid owner never receives or creates an instance.
     */
    fun obtain(
        ownerId: Any,
        ownerValid: Boolean,
        factory: () -> T,
        destroy: (T) -> Unit
    ): Acquisition<T>? {
        if (!ownerValid) {
            clear(destroy)
            return null
        }
        val existing = instance
        if (existing != null && this.ownerId == ownerId) {
            return Acquisition(existing, false, lastInitDurationMs, createdAtMillis, initCount)
        }
        // New or previously invalid Activity: release the old instance first.
        clear(destroy)
        val started = clock()
        val created = factory()
        val finished = clock()
        this.ownerId = ownerId
        instance = created
        lastInitDurationMs = (finished - started).coerceAtLeast(0L)
        createdAtMillis = finished
        initCount++
        return Acquisition(created, true, lastInitDurationMs, createdAtMillis, initCount)
    }

    fun peek(ownerId: Any, ownerValid: Boolean): T? {
        if (!ownerValid || this.ownerId != ownerId) return null
        return instance
    }

    /** Releases the instance. When [ownerId] is supplied, only that owner's instance is released. */
    fun release(ownerId: Any? = null, destroy: ((T) -> Unit)? = null): T? {
        if (ownerId != null && this.ownerId != ownerId) return null
        val old = instance
        instance = null
        this.ownerId = null
        if (old != null && destroy != null) destroy(old)
        return old
    }

    private fun clear(destroy: (T) -> Unit) {
        val old = instance ?: return
        instance = null
        ownerId = null
        destroy(old)
    }
}

/** Pure navigation choices for a reused WebView. */
object CrestWebViewReuse {
    /**
     * A fresh instance always needs its initial URL. A reused usable instance keeps its
     * current URL, history, and scroll position and is not reloaded unless it has no
     * allowed page (for example `about:blank` after a failed load). Explicit Reload is
     * handled directly by the Reload button, never by reopening the dialog.
     */
    fun shouldLoadUrl(
        reusedInstance: Boolean,
        currentUrl: String?,
        isAllowedUrl: (String?) -> Boolean
    ): Boolean {
        if (!reusedInstance) return true
        if (!isAllowedUrl(currentUrl)) return true
        return false
    }

    /** Whether an already visible/reused page can offer Import immediately on reopen. */
    fun canImportExistingPage(
        currentUrl: String?,
        progress: Int,
        navigationFailed: Boolean,
        isAllowedUrl: (String?) -> Boolean
    ): Boolean {
        if (navigationFailed) return false
        if (!isAllowedUrl(currentUrl)) return false
        return progress >= 100
    }
}

/** Result of acquiring the per-Activity reusable WebView. */
data class CrestWebViewHandle(
    val webView: WebView,
    val created: Boolean,
    val initDurationMs: Long,
    val createdAtMillis: Long
)

/**
 * Owns at most one reusable [WebView] per valid Activity lifecycle.
 *
 * - Lazy creation: obtain() constructs the WebView only when first needed.
 * - Reuse: later obtains for the same live Activity return the same instance so URL,
 *   back/forward history, and scroll position are preserved without a reload.
 * - Lifecycle safety: Activity destruction (or opening from a different Activity)
 *   destroys the old WebView on the main thread before another can be created.
 * - Standard browser caching/storage: `LOAD_DEFAULT` with cookies/localStorage/disk
 *   cache left intact; nothing is ever cleared here.
 */
object CrestWebsiteWebViewManager {
    private val slot = CrestActivitySlot<WebView>()
    private var registeredApp: Application? = null
    private var savedScrollX = 0
    private var savedScrollY = 0
    private var savedScrollOwner: Activity? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun isValid(activity: Activity): Boolean =
        !activity.isFinishing && !activity.isDestroyed

    fun obtain(activity: Activity): CrestWebViewHandle? {
        val app = activity.application
        registerLifecycle(app)
        if (savedScrollOwner !== activity) savedScrollOwner = null
        val acquisition = slot.obtain(
            ownerId = activity,
            ownerValid = isValid(activity),
            factory = {
                val web = WebView(activity)
                configureStandardSettings(web)
                web
            },
            destroy = { old -> destroySafely(old) }
        ) ?: return null
        return CrestWebViewHandle(
            webView = acquisition.value,
            created = acquisition.created,
            initDurationMs = acquisition.initDurationMs,
            createdAtMillis = acquisition.createdAtMillis
        )
    }

    fun peek(activity: Activity): WebView? {
        return slot.peek(activity, isValid(activity))
    }

    /** Remember the scroll offset before detaching the WebView from a dismissed dialog. */
    fun rememberScroll(activity: Activity, webView: WebView) {
        if (slot.peek(activity, isValid(activity)) !== webView) return
        try {
            savedScrollX = webView.scrollX
            savedScrollY = webView.scrollY
            savedScrollOwner = activity
        } catch (_: Throwable) {
            // Best-effort; the WebView remains usable even if scroll cannot be read.
        }
    }

    /** Restore the remembered scroll offset after reattaching the WebView to a new dialog. */
    fun restoreScroll(activity: Activity, webView: WebView) {
        if (savedScrollOwner != activity) return
        if (slot.peek(activity, true) !== webView) return
        val x = savedScrollX
        val y = savedScrollY
        try {
            webView.post { runCatching { webView.scrollTo(x, y) } }
        } catch (_: Throwable) {
            // Ignore.
        }
    }

    /**
     * Called when the dialog is dismissed or its view is destroyed. Detaches clients and
     * the view hierarchy but keeps the live WebView (URL/history/scroll/loading) reusable
     * for the same Activity. Never clears cache, cookies, or storage.
     */
    fun detachForReuse(activity: Activity, webView: WebView) {
        if (slot.peek(activity, isValid(activity)) !== webView) return
        rememberScroll(activity, webView)
        try {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
        } catch (_: Throwable) {
            // Best-effort detach.
        }
    }

    /** Discards an unusable instance (for example after a render process crash). */
    fun invalidate(activity: Activity, webView: WebView?) {
        if (savedScrollOwner === activity) savedScrollOwner = null
        val current = slot.peek(activity, true) ?: return
        if (webView != null && current !== webView) return
        slot.release(ownerId = activity, destroy = { old -> destroySafely(old) })
    }

    /** Destroys the WebView owned by [activity] immediately (used on Activity destroy). */
    fun releaseActivity(activity: Activity, destroy: Boolean = true) {
        if (savedScrollOwner == activity) savedScrollOwner = null
        if (destroy) {
            slot.release(ownerId = activity, destroy = { old -> destroySafely(old) })
        } else {
            slot.release(ownerId = activity, destroy = null)
        }
    }

    private fun registerLifecycle(app: Application) {
        if (registeredApp === app) return
        registeredApp = app
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityDestroyed(activity: Activity) {
                releaseActivity(activity, destroy = true)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureStandardSettings(web: WebView) {
        web.settings.apply {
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
            // Standard WebView caching. Cookies, localStorage, disk cache, and history are
            // intentionally preserved between reopens and are never cleared by Crest.
            cacheMode = WebSettings.LOAD_DEFAULT
        }
    }

    private fun destroySafely(web: WebView) {
        val work = Runnable {
            try {
                web.stopLoading()
                web.webChromeClient = null
                web.webViewClient = WebViewClient()
                (web.parent as? ViewGroup)?.removeView(web)
                web.removeAllViews()
                web.destroy()
            } catch (_: Throwable) {
                // Best-effort cleanup; nothing else to release.
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            work.run()
        } else {
            mainHandler.post(work)
        }
    }
}
