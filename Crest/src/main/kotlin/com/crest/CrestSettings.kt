package com.crest

import android.content.Context
import android.content.SharedPreferences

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

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun readCredentials(): AuthorizedCredentials {
        val p = prefs ?: return AuthorizedCredentials()
        return AuthorizedCredentials(
            apiBaseUrl = p.getString(KEY_API_BASE_URL, null)?.trim()?.takeIf { it.isNotEmpty() },
            apiKey = p.getString(KEY_API_KEY, null)?.trim()?.takeIf { it.isNotEmpty() },
            bearerToken = p.getString(KEY_BEARER_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() }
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

        val p = prefs ?: return "Settings storage is not initialized."
        p.edit()
            .putString(KEY_API_BASE_URL, apiBaseUrl?.trim().orEmpty())
            .putString(KEY_API_KEY, apiKey?.trim().orEmpty())
            .putString(KEY_BEARER_TOKEN, bearerToken?.trim().orEmpty())
            .apply()
        return null
    }

    fun getLastStatus(): String {
        return prefs?.getString(KEY_LAST_STATUS, null)
            ?.takeIf { it.isNotBlank() }
            ?: "Not tested yet."
    }

    fun setLastStatus(diagnostic: DiagnosticResult) {
        val safeSummary = buildString {
            append(CrestAccessDiagnostics.redactSecrets(diagnostic.message))
            if (!diagnostic.detail.isNullOrBlank()) {
                append("\n")
                append(CrestAccessDiagnostics.redactSecrets(diagnostic.detail))
            }
        }
        prefs?.edit()?.putString(KEY_LAST_STATUS, safeSummary)?.apply()
    }

    fun clear() {
        prefs?.edit()?.clear()?.apply()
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
