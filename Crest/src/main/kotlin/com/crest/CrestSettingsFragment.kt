package com.crest

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Programmatic settings dialog registered via CloudStream's `Plugin.openSettings`.
 * Uses standard Android widgets so no extra XML resources or dependencies are required.
 */
class CrestSettingsFragment : AppCompatDialogFragment() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @SuppressLint("SetTextI18n")
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        CrestSettings.init(ctx)
        val existing = CrestSettings.readCredentials()
        val pad = (16 * resources.displayMetrics.density).toInt()

        fun sectionHeader(title: String): TextView = TextView(ctx).apply {
            text = title
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, pad, 0, 4)
        }

        fun helperText(message: String): TextView = TextView(ctx).apply {
            text = message
            textSize = 12f
            setPadding(0, 0, 0, pad / 2)
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        // ---- Connection ----
        container.addView(sectionHeader("CONNECTION"))

        val activeModeText = TextView(ctx).apply {
            textSize = 13f
            setPadding(0, 0, 0, pad / 4)
        }

        fun updateModeLabel() {
            val creds = CrestSettings.readCredentials()
            val mode = CrestDataSourceSelector.resolveMode(creds)
            val target = if (mode == DataSourceMode.ORIGINAL_HTML) {
                CrestProvider.DEFAULT_MAIN_URL
            } else {
                CrestAccessDiagnostics.redactSecrets(creds.apiBaseUrl.orEmpty())
            }
            activeModeText.text = "Active Mode: ${mode.displayName}\nTarget: $target"
        }
        updateModeLabel()

        val statusLabel = TextView(ctx).apply {
            text = "Connection Status"
            textSize = 13f
            setPadding(0, pad / 4, 0, 0)
        }
        val statusText = TextView(ctx).apply {
            text = CrestSettings.getLastStatus()
            setPadding(0, 4, 0, pad / 4)
        }
        val challengeNote = helperText(
            "An HTTP 403 response with CF-Mitigated: challenge means Cloudflare blocked the " +
                "request before the site's HTML was returned. That is an access failure, not a " +
                "parsing failure. Crest reports it accurately and does not bypass challenges."
        )

        // Only the latest sanitized traffic record is kept; no request history is retained.
        var latestTraffic: String? = CrestSettings.getLastTraffic()

        // ---- Website Browser (manual page import) ----
        CrestImportedPages.init(ctx)
        container.addView(sectionHeader("WEBSITE BROWSER"))

        val browserNote = helperText(
            "Opens $SITE_HOME_URL in a visible browser. Complete Cloudflare verification and " +
                "browse manually, then press Import Current Page inside the browser. Imported " +
                "snapshots are used only for the exact page URL you imported; no browser cookies " +
                "are copied into Crest's HTTP client. Snapshots expire after 24 hours (maximum " +
                "${ImportedPagesStore.MAX_SNAPSHOTS} pages)."
        )

        val lastImportedText = TextView(ctx).apply {
            textSize = 12f
            setPadding(0, pad / 4, 0, pad / 4)
        }

        fun refreshLastImported() {
            val last = CrestImportedPages.lastImported()
            lastImportedText.text = if (last == null) {
                "Last imported page: (none)"
            } else {
                buildString {
                    append("Last imported page: ")
                    append(CrestAccessDiagnostics.redactSecrets(last.url))
                    append('\n')
                    append("Title: ")
                    append(CrestAccessDiagnostics.redactSecrets(last.title.ifBlank { "(untitled)" }))
                    append('\n')
                    append("Type: ")
                    append(last.pageType?.displayName ?: "Unidentified page")
                    append('\n')
                    append("Video cards: ")
                    append(last.cardCount)
                    append('\n')
                    append("Imported: ")
                    append(ImportedPagesStore.formatTimestamp(last.importedAtMillis))
                    append(" (")
                    append(last.htmlChars)
                    append(" chars)")
                }
            }
        }
        refreshLastImported()

        fun openWebsiteBrowser() {
            val dialog = CrestWebsiteWebViewDialog().apply {
                onSnapshotChanged = {
                    refreshLastImported()
                }
            }
            val manager = activity?.supportFragmentManager ?: return
            if (manager.isStateSaved) return
            dialog.show(manager, "CrestWebsiteWebViewDialog")
        }

        val openBrowserButton = Button(ctx).apply {
            text = "Open UncutMaza Website"
            setOnClickListener { openWebsiteBrowser() }
        }

        val clearImportedButton = Button(ctx).apply {
            text = "Clear Imported Pages"
            setOnClickListener {
                AlertDialog.Builder(ctx)
                    .setTitle("Clear imported pages?")
                    .setMessage(
                        "This removes all user-imported page snapshots stored by Crest. " +
                            "Saved API settings are not affected."
                    )
                    .setPositiveButton("Clear") { _, _ ->
                        CrestImportedPages.clear()
                        refreshLastImported()
                        Toast.makeText(ctx, "Imported pages cleared", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        // ---- Actions ----
        container.addView(sectionHeader("ACTIONS"))

        val detailsText = TextView(ctx).apply {
            text = latestTraffic ?: "No sanitized traffic diagnostic available yet."
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(0, 4, 0, pad / 2)
            visibility = View.GONE
        }

        val detailsButton = Button(ctx).apply {
            text = "Show Technical Details"
            setOnClickListener {
                if (detailsText.visibility == View.GONE) {
                    detailsText.visibility = View.VISIBLE
                    text = "Hide Technical Details"
                } else {
                    detailsText.visibility = View.GONE
                    text = "Show Technical Details"
                }
            }
        }

        val copyButton = Button(ctx).apply {
            text = "Copy Diagnostics"
            setOnClickListener {
                val sanitized = latestTraffic
                    ?: CrestAccessDiagnostics.redactSecrets(statusText.text?.toString())
                val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Crest Diagnostics", sanitized))
                    Toast.makeText(ctx, "Diagnostics copied", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(ctx, "Clipboard unavailable", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val apiUrlInput = EditText(ctx).apply {
            hint = "Authorized API base URL (https:// required)"
            setText(existing.apiBaseUrl.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }

        val apiKeyInput = EditText(ctx).apply {
            hint = "Authorized API key (optional)"
            setText(existing.apiKey.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }

        val tokenInput = EditText(ctx).apply {
            hint = "Authorized Bearer token (optional)"
            setText(existing.bearerToken.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }

        val testButton = Button(ctx).apply {
            text = "Test Connection"
            setOnClickListener {
                val apiUrl = apiUrlInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                if (apiUrl != null && !CrestNetwork.isValidHttpsUrl(apiUrl)) {
                    statusText.text = "[Authorized API Source]\n" +
                        "Authorized API base URL must be a valid HTTPS URL without embedded credentials. " +
                        "No credentials were sent."
                    return@setOnClickListener
                }

                isEnabled = false
                val targetUrl = apiUrl ?: CrestProvider.DEFAULT_MAIN_URL
                val testedMode = if (apiUrl != null) {
                    "Authorized API Source"
                } else {
                    "Original HTML Source"
                }
                statusText.text =
                    "Testing $testedMode (${CrestAccessDiagnostics.redactSecrets(targetUrl)})..."

                // Use the currently typed values for this one-off connection test without persisting secrets.
                val testNetwork = CrestNetwork(
                    transport = CloudStreamHttpTransport,
                    timeoutSeconds = CrestNetwork.DEFAULT_TIMEOUT_SECONDS,
                    credentialsProvider = {
                        AuthorizedCredentials(
                            apiBaseUrl = apiUrl,
                            apiKey = apiKeyInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                            bearerToken = tokenInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                        )
                    }
                )
                uiScope.launch {
                    val diagnostic = withContext(Dispatchers.IO) {
                        testNetwork.testConnection(targetUrl)
                    }
                    CrestSettings.setLastStatus(diagnostic)
                    statusText.text = "[$testedMode]\n${CrestSettings.getLastStatus()}"
                    latestTraffic = diagnostic.traffic?.format()
                    detailsText.text =
                        latestTraffic ?: "No sanitized traffic diagnostic available yet."
                    isEnabled = true
                }
            }
        }

        // ---- Authorized API ----
        val apiSectionLabel = sectionHeader("AUTHORIZED API (OPTIONAL)")

        val noteText = helperText(
            "HTTPS is required. API Key and Bearer Token are sent ONLY to the configured " +
                "Authorized API origin (never to the original HTML site). Browser login does not " +
                "authenticate this separate HTTP client. Do not enter Cloudflare clearance cookies. " +
                "Stored in app-private SharedPreferences (not plugin-encrypted)."
        )

        val clearButton = Button(ctx).apply {
            text = "Clear Settings"
            setOnClickListener {
                AlertDialog.Builder(ctx)
                    .setTitle("Clear Crest settings?")
                    .setMessage(
                        "This removes the saved API URL, API key, Bearer token, and last " +
                            "diagnostics. Imported pages are cleared separately with " +
                            "\"Clear Imported Pages\". The website itself is not changed."
                    )
                    .setPositiveButton("Clear") { _, _ ->
                        CrestSettings.clear()
                        apiUrlInput.setText("")
                        apiKeyInput.setText("")
                        tokenInput.setText("")
                        updateModeLabel()
                        statusText.text =
                            "Settings cleared. Active mode reverted to Original HTML Source."
                        latestTraffic = null
                        detailsText.text = "No sanitized traffic diagnostic available yet."
                        detailsText.visibility = View.GONE
                        detailsButton.text = "Show Technical Details"
                        Toast.makeText(ctx, "Crest settings cleared", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        container.addView(activeModeText)
        container.addView(statusLabel)
        container.addView(statusText)
        container.addView(challengeNote)
        container.addView(browserNote)
        container.addView(openBrowserButton)
        container.addView(lastImportedText)
        container.addView(clearImportedButton)
        container.addView(testButton)
        container.addView(copyButton)
        container.addView(detailsButton)
        container.addView(detailsText)
        container.addView(apiSectionLabel)
        container.addView(noteText)
        container.addView(apiUrlInput)
        container.addView(apiKeyInput)
        container.addView(tokenInput)
        container.addView(clearButton)

        val scrollView = ScrollView(ctx).apply { addView(container) }

        return AlertDialog.Builder(ctx)
            .setTitle("Crest Settings")
            .setView(scrollView)
            .setPositiveButton("Save") { _, _ ->
                val error = CrestSettings.saveCredentials(
                    apiBaseUrl = apiUrlInput.text?.toString(),
                    apiKey = apiKeyInput.text?.toString(),
                    bearerToken = tokenInput.text?.toString()
                )
                if (error != null) {
                    Toast.makeText(ctx, error, Toast.LENGTH_LONG).show()
                } else {
                    updateModeLabel()
                    Toast.makeText(ctx, "Crest settings saved", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .create()
    }

    override fun onDestroyView() {
        uiScope.cancel()
        super.onDestroyView()
    }

    companion object {
        private const val SITE_HOME_URL = ImportedPagesStore.SITE_HOME_URL
    }
}
