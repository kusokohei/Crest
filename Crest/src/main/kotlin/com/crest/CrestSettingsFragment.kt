package com.crest

import android.annotation.SuppressLint
import android.app.Dialog
import android.os.Bundle
import android.text.InputType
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

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val statusLabel = TextView(ctx).apply {
            text = "Connection Status"
            textSize = 14f
        }
        val statusText = TextView(ctx).apply {
            text = CrestSettings.getLastStatus()
            setPadding(0, 4, 0, pad / 2)
        }

        val noteText = TextView(ctx).apply {
            text = "Optional authorized API settings only. Do not enter Cloudflare clearance " +
                "cookies. Stored in app-private SharedPreferences (not plugin-encrypted)."
            textSize = 12f
            setPadding(0, 0, 0, pad / 2)
        }

        val apiUrlInput = EditText(ctx).apply {
            hint = "Authorized API base URL (optional)"
            setText(existing.apiBaseUrl.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }

        val apiKeyInput = EditText(ctx).apply {
            hint = "Authorized API key (optional)"
            setText(existing.apiKey.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val tokenInput = EditText(ctx).apply {
            hint = "Authorized Bearer token (optional)"
            setText(existing.bearerToken.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val testButton = Button(ctx).apply {
            text = "Test Connection"
            setOnClickListener {
                isEnabled = false
                statusText.text = "Testing connection..."
                val targetUrl = apiUrlInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: CrestProvider.DEFAULT_MAIN_URL
                uiScope.launch {
                    val diagnostic = withContext(Dispatchers.IO) {
                        CrestNetwork.default().testConnection(targetUrl)
                    }
                    CrestSettings.setLastStatus(diagnostic)
                    statusText.text = CrestSettings.getLastStatus()
                    isEnabled = true
                }
            }
        }

        val clearButton = Button(ctx).apply {
            text = "Clear Settings"
            setOnClickListener {
                CrestSettings.clear()
                apiUrlInput.setText("")
                apiKeyInput.setText("")
                tokenInput.setText("")
                statusText.text = "Settings cleared."
                Toast.makeText(ctx, "Crest settings cleared", Toast.LENGTH_SHORT).show()
            }
        }

        container.addView(statusLabel)
        container.addView(statusText)
        container.addView(testButton)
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
}
