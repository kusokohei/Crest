package com.crest

import android.content.Context
import android.content.SharedPreferences

/**
 * Small storage abstraction so settings persistence can be unit-tested
 * without Android SharedPreferences or Robolectric.
 */
interface CrestKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun clear()
}

private class SharedPrefsStore(private val prefs: SharedPreferences) : CrestKeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
    override fun clear() {
        prefs.edit().clear().apply()
    }
}

/**
 * Manages optional website-owner-authorized settings for Crest.
 *
 * Security limitation:
 * Standard Android `SharedPreferences` (`MODE_PRIVATE`) is sandboxed to the host app
 * but is NOT hardware-encrypted by this plugin. Adding `security-crypto` / Keystore
 * wrappers is omitted to avoid heavy extra dependencies inside a `.cs3` plugin.
 * Do NOT store Cloudflare challenge-clearance cookies (`cf_clearance`, `__cf_bm`) here.
 */
object CrestSettings {
    private const val PREFS_NAME = "crest_settings"
    private const val KEY_API_BASE_URL = "api_base_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_BEARER_TOKEN = "bearer_token"
    private const val KEY_LAST_STATUS = "last_status"
    private const val KEY_LAST_TRAFFIC = "last_traffic"
    private const val KEY_LAST_CLASSIFICATION = "last_classification"
    private const val KEY_AUTO_IMPORT_HOMEPAGE = "auto_import_homepage"

    @Volatile
    private var store: CrestKeyValueStore? = null

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        store = SharedPrefsStore(prefs)
    }

    internal fun initForTest(customStore: CrestKeyValueStore) {
        store = customStore
    }

    fun readCredentials(): AuthorizedCredentials {
        val s = store ?: return AuthorizedCredentials()
        return AuthorizedCredentials(
            apiBaseUrl = s.getString(KEY_API_BASE_URL)?.trim()?.takeIf { it.isNotEmpty() },
            apiKey = s.getString(KEY_API_KEY)?.trim()?.takeIf { it.isNotEmpty() },
            bearerToken = s.getString(KEY_BEARER_TOKEN)?.trim()?.takeIf { it.isNotEmpty() }
        )
    }

    /**
     * Saves optional settings. Returns an error message if a rejected value
     * (such as a Cloudflare challenge cookie) is supplied, or null on success.
     */
    fun saveCredentials(
        apiBaseUrl: String?,
        apiKey: String?,
        bearerToken: String?
    ): String? {
        if (CrestAccessDiagnostics.containsChallengeCookie(apiKey) ||
            CrestAccessDiagnostics.containsChallengeCookie(bearerToken)
        ) {
            return "Cloudflare challenge-clearance cookies are not accepted."
        }

        val trimmedUrl = apiBaseUrl?.trim().orEmpty()
        if (trimmedUrl.isNotEmpty() && !CrestNetwork.isValidHttpsUrl(trimmedUrl)) {
            return "Authorized API base URL must be a valid HTTPS URL without embedded credentials."
        }

        val s = store ?: return "Settings storage is not initialized."
        s.putString(KEY_API_BASE_URL, apiBaseUrl?.trim().orEmpty())
        s.putString(KEY_API_KEY, apiKey?.trim().orEmpty())
        s.putString(KEY_BEARER_TOKEN, bearerToken?.trim().orEmpty())
        return null
    }

    /**
     * Removes only the saved API credentials, leaving diagnostics, status history, and
     * imported page snapshots untouched. Active mode reverts to Original HTML Source.
     */
    fun clearCredentials() {
        val s = store ?: return
        s.putString(KEY_API_BASE_URL, "")
        s.putString(KEY_API_KEY, "")
        s.putString(KEY_BEARER_TOKEN, "")
    }

    /**
     * Automatic homepage import is enabled by default. The stored value is only ever
     * "true" or "false"; missing/unknown values keep the default enabled behavior.
     */
    fun isAutoImportHomepageEnabled(): Boolean {
        return store?.getString(KEY_AUTO_IMPORT_HOMEPAGE)?.trim()?.lowercase() != "false"
    }

    fun setAutoImportHomepageEnabled(enabled: Boolean) {
        store?.putString(KEY_AUTO_IMPORT_HOMEPAGE, if (enabled) "true" else "false")
    }

    fun getLastStatus(): String {
        return store?.getString(KEY_LAST_STATUS)
            ?.takeIf { it.isNotBlank() }
            ?: "Not tested yet."
    }

    /** Classification of the most recent connection test, or null when never tested. */
    fun getLastClassification(): AccessStatus? {
        val name = store?.getString(KEY_LAST_CLASSIFICATION)?.takeIf { it.isNotBlank() } ?: return null
        return AccessStatus.values().firstOrNull { it.name == name }
    }

    fun setLastStatus(diagnostic: DiagnosticResult) {
        val safeSummary = buildString {
            append(CrestAccessDiagnostics.redactSecrets(diagnostic.message))
            if (!diagnostic.detail.isNullOrBlank()) {
                append("\n")
                append(CrestAccessDiagnostics.redactSecrets(diagnostic.detail))
            }
        }
        store?.putString(KEY_LAST_STATUS, safeSummary)
        // Keep only the latest sanitized traffic record; no request history is retained.
        store?.putString(KEY_LAST_TRAFFIC, diagnostic.traffic?.format().orEmpty())
        store?.putString(KEY_LAST_CLASSIFICATION, diagnostic.status.name)
    }

    /**
     * Returns the latest sanitized traffic diagnostic, or null when none is available.
     */
    fun getLastTraffic(): String? {
        return store?.getString(KEY_LAST_TRAFFIC)?.takeIf { it.isNotBlank() }
    }

    fun clear() {
        store?.clear()
    }

    /**
     * Returns a redacted status summary safe for display or logging.
     */
    fun redactedSummary(creds: AuthorizedCredentials = readCredentials()): String {
        val apiBase = creds.apiBaseUrl?.let { CrestAccessDiagnostics.redactSecrets(it) } ?: "(none)"
        val keyState = if (creds.apiKey.isNullOrBlank()) "(not set)" else "[REDACTED]"
        val tokenState = if (creds.bearerToken.isNullOrBlank()) "(not set)" else "[REDACTED]"
        return "API URL: $apiBase | API Key: $keyState | Token: $tokenState"
    }
}
