package com.crest

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.widget.SwitchCompat
import androidx.coordinatorlayout.widget.CoordinatorLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min

/**
 * Modern bottom-sheet Settings screen registered via CloudStream's `Plugin.openSettings`.
 *
 * Built programmatically with standard AppCompat widgets plus the host-provided Material
 * [BottomSheetDialogFragment] container, so no XML resources or bundled Material libraries
 * are needed. All status values are derived from the persisted diagnostics and imported
 * snapshot store; opening the website browser is never reported as a successful HTTP
 * connection.
 */
class CrestSettingsFragment : BottomSheetDialogFragment() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var sheetRoot: View? = null
    private var latestTraffic: String? = null
    private var lastClassification: AccessStatus? = null
    private var lastStatusText: String = "Not tested yet."
    private var isTesting = false
    private var apiTestSummary: String? = null
    private var apiChallenge: Boolean = false
    private var connectionNotice: String? = null
    private var snapshots: List<ImportedPageSummary> = emptyList()

    // Website Browser
    private lateinit var browserBadge: CrestBadgeView
    private lateinit var browserReadinessText: AppCompatTextView
    private lateinit var browserLastPageRow: CrestInfoRow
    private lateinit var browserUrlRow: CrestInfoRow
    private lateinit var browserTypeRow: CrestInfoRow
    private lateinit var browserCardsRow: CrestInfoRow
    private lateinit var browserTimeRow: CrestInfoRow
    private lateinit var browserHomepageWarning: AppCompatTextView
    private lateinit var autoImportSwitch: SwitchCompat
    private lateinit var openBrowserButton: AppCompatButton
    private lateinit var openHomepageButton: AppCompatButton

    // Provider Connection
    private lateinit var htmlStatusRow: CrestStatusRow
    private lateinit var snapshotStatusRow: CrestStatusRow
    private lateinit var apiStatusRow: CrestStatusRow
    private lateinit var activeModeRow: CrestInfoRow
    private lateinit var challengeBanner: AppCompatTextView
    private lateinit var noticeBanner: AppCompatTextView
    private lateinit var testButton: AppCompatButton

    // Authorized API
    private lateinit var apiCard: CrestExpandableCard
    private lateinit var apiUrlField: CrestInputField
    private lateinit var apiKeyField: CrestInputField
    private lateinit var tokenField: CrestInputField
    private lateinit var apiFormError: AppCompatTextView

    // Diagnostics
    private lateinit var detailsExpandable: CrestExpandableCard
    private lateinit var detailsText: AppCompatTextView

    // Imported Pages
    private lateinit var storedCountRow: CrestInfoRow
    private lateinit var importedLastPageRow: CrestInfoRow
    private lateinit var importedTypeRow: CrestInfoRow
    private lateinit var importedCardsRow: CrestInfoRow
    private lateinit var importedTimeRow: CrestInfoRow
    private lateinit var importedExpiryRow: CrestInfoRow

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        CrestSettings.init(ctx)
        CrestImportedPages.init(ctx)
        latestTraffic = CrestSettings.getLastTraffic()
        lastClassification = CrestSettings.getLastClassification()
        lastStatusText = CrestSettings.getLastStatus()
        val root = buildSheet(ctx)
        sheetRoot = root
        val now = System.currentTimeMillis()
        bindBrowser(now)
        bindImportedPages(now)
        bindConnection()
        bindDiagnostics(now)
        return root
    }

    override fun onStart() {
        super.onStart()
        attachToExistingBrowser()
        styleBottomSheet()
        refreshSnapshots()
        val touchMode = sheetRoot?.isInTouchMode ?: true
        if (!touchMode && ::openBrowserButton.isInitialized) {
            openBrowserButton.requestFocus()
        }
    }

    override fun onDestroyView() {
        uiScope.cancel()
        sheetRoot = null
        super.onDestroyView()
    }

    // ---------------------------------------------------------------------
    // Layout
    // ---------------------------------------------------------------------

    private fun buildSheet(ctx: Context): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = CrestUi.topRounded(ctx, CrestPalette.Sheet, 26)
        }
        val handle = View(ctx).apply {
            background = CrestUi.rounded(ctx, CrestPalette.Handle, 2)
        }
        root.addView(
            handle,
            LinearLayout.LayoutParams(CrestUi.dp(ctx, 38), CrestUi.dp(ctx, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = CrestUi.dp(ctx, 10)
                bottomMargin = CrestUi.dp(ctx, 2)
            }
        )

        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(CrestUi.dp(ctx, 20), CrestUi.dp(ctx, 10), CrestUi.dp(ctx, 20), CrestUi.dp(ctx, 28))
        }
        scroll.addView(content)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        )

        content.addView(buildHeader(ctx))
        buildWebsiteBrowserSection(ctx, content)
        buildConnectionSection(ctx, content)
        buildAuthorizedApiSection(ctx, content)
        buildDiagnosticsSection(ctx, content)
        buildImportedPagesSection(ctx, content)
        buildDangerZoneSection(ctx, content)
        return root
    }

    private fun buildHeader(ctx: Context): View {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, CrestUi.dp(ctx, 6), 0, CrestUi.dp(ctx, 18))
        }
        val logo = AppCompatTextView(ctx).apply {
            text = "C"
            textSize = 19f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(CrestPalette.Accent)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = CrestUi.rounded(
                ctx,
                CrestUi.blend(CrestPalette.Accent, CrestPalette.Card, 0.18f),
                14,
                CrestUi.blend(CrestPalette.Accent, CrestPalette.Card, 0.45f),
                1f
            )
            layoutParams = LinearLayout.LayoutParams(CrestUi.dp(ctx, 44), CrestUi.dp(ctx, 44))
            contentDescription = "Crest"
        }
        header.addView(logo)

        val titles = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(CrestUi.dp(ctx, 12), 0, CrestUi.dp(ctx, 8), 0)
        }
        titles.addView(AppCompatTextView(ctx).apply {
            text = "CREST"
            textSize = 10.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            letterSpacing = 0.16f
            setTextColor(CrestPalette.Accent)
            includeFontPadding = false
        })
        titles.addView(CrestUi.titleText(ctx, "Settings", 22f).apply {
            setPadding(0, CrestUi.dp(ctx, 2), 0, 0)
        })
        titles.addView(CrestUi.bodyText(ctx, "Provider configuration and website access.", 12.5f).apply {
            setPadding(0, CrestUi.dp(ctx, 3), 0, 0)
        })
        titles.addView(CrestUi.bodyText(
            ctx,
            "Crest NSFW extension v${CrestSettingsStatus.EXTENSION_VERSION} · Automatic homepage import + Authorized API",
            11f
        ).apply {
            alpha = 0.82f
            setPadding(0, CrestUi.dp(ctx, 5), 0, 0)
        })
        header.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val close = AppCompatTextView(ctx).apply {
            text = "✕"
            textSize = 15f
            setTextColor(CrestPalette.SecondaryText)
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = CrestUi.dp(ctx, 44)
            minHeight = CrestUi.dp(ctx, 44)
            background = CrestUi.focusableBackground(
                ctx,
                CrestPalette.Elevated,
                22,
                CrestPalette.Border,
                1f,
                CrestPalette.Accent
            )
            isFocusable = true
            isClickable = true
            contentDescription = "Close settings"
            setOnClickListener { dismissAllowingStateLoss() }
        }
        header.addView(close)
        return header
    }

    private fun buildWebsiteBrowserSection(ctx: Context, content: LinearLayout) {
        content.addView(CrestUi.sectionLabel(ctx, "Website Browser"))
        val card = CrestUi.card(ctx)
        card.addView(CrestUi.titleText(ctx, CrestSettingsStatus.WEBSITE_NAME, 16f))
        card.addView(CrestUi.bodyText(ctx, CrestSettingsStatus.WEBSITE_URL, 12.5f, CrestPalette.Accent).apply {
            setPadding(0, CrestUi.dp(ctx, 4), 0, 0)
            setTextIsSelectable(true)
        })
        browserBadge = CrestBadgeView(ctx)
        card.addView(browserBadge, CrestUi.childParams(ctx, topDp = 9))
        browserReadinessText = CrestUi.bodyText(ctx, "", 12f).apply {
            setPadding(0, CrestUi.dp(ctx, 8), 0, 0)
        }
        card.addView(browserReadinessText)

        autoImportSwitch = SwitchCompat(ctx).apply {
            text = "Automatically import homepage after it loads"
            textSize = 13f
            isChecked = CrestSettings.isAutoImportHomepageEnabled()
            setPadding(0, CrestUi.dp(ctx, 4), 0, 0)
            setOnCheckedChangeListener { _, checked ->
                CrestSettings.setAutoImportHomepageEnabled(checked)
                bindBrowser(System.currentTimeMillis())
            }
        }
        card.addView(autoImportSwitch, CrestUi.childParams(ctx, topDp = 8))
        card.addView(CrestUi.bodyText(
            ctx,
            "When enabled, Crest observes the visible browser and imports the root homepage " +
                "only after the video listing has a stable card count. Complete any verification " +
                "manually; Crest never clicks challenges or reloads the page.",
            11.5f
        ).apply {
            setPadding(0, CrestUi.dp(ctx, 4), 0, 0)
            alpha = 0.9f
        })

        card.addView(CrestUi.divider(ctx, 12, 4))
        browserLastPageRow = CrestInfoRow(ctx, "Last imported page")
        browserUrlRow = CrestInfoRow(ctx, "Page URL")
        browserTypeRow = CrestInfoRow(ctx, "Detected page type")
        browserCardsRow = CrestInfoRow(ctx, "Detected video cards")
        browserTimeRow = CrestInfoRow(ctx, "Last import time")
        card.addView(browserLastPageRow)
        card.addView(browserUrlRow)
        card.addView(browserTypeRow)
        card.addView(browserCardsRow)
        card.addView(browserTimeRow)

        browserHomepageWarning = AppCompatTextView(ctx).apply {
            visibility = View.GONE
            setTextIsSelectable(true)
        }
        CrestUi.styleBanner(browserHomepageWarning, CrestBadgeTone.WARNING)
        card.addView(browserHomepageWarning, CrestUi.childParams(ctx, topDp = 10))

        card.addView(CrestUi.divider(ctx, 8, 12))
        openBrowserButton = CrestUi.button(ctx, "Open Website Browser", CrestButtonStyle.PRIMARY) {
            openWebsiteBrowser()
        }
        card.addView(openBrowserButton, CrestUi.childParams(ctx))
        openHomepageButton = CrestUi.button(ctx, "Open Homepage in Browser", CrestButtonStyle.SECONDARY) {
            openWebsiteBrowser(openHomepage = true)
        }
        card.addView(openHomepageButton, CrestUi.childParams(ctx, topDp = 8))
        val refreshButton = CrestUi.button(ctx, "Refresh Status", CrestButtonStyle.SECONDARY) {
            refreshSnapshots()
        }
        card.addView(refreshButton, CrestUi.childParams(ctx, topDp = 8))
        card.addView(CrestUi.bodyText(ctx, CrestSettingsStatus.BROWSER_NOTE, 11.5f).apply {
            setPadding(0, CrestUi.dp(ctx, 10), 0, 0)
            alpha = 0.9f
        })
        content.addView(card)
    }

    private fun buildConnectionSection(ctx: Context, content: LinearLayout) {
        content.addView(CrestUi.sectionLabel(ctx, "Provider Connection"))
        val card = CrestUi.card(ctx)

        htmlStatusRow = CrestStatusRow(ctx, "Original HTML source")
        snapshotStatusRow = CrestStatusRow(ctx, "Imported snapshot availability")
        apiStatusRow = CrestStatusRow(ctx, "Authorized API configuration")
        card.addView(htmlStatusRow)
        card.addView(CrestUi.divider(ctx, 6, 6))
        card.addView(snapshotStatusRow)
        card.addView(CrestUi.divider(ctx, 6, 6))
        card.addView(apiStatusRow)
        card.addView(CrestUi.divider(ctx, 8, 4))
        activeModeRow = CrestInfoRow(ctx, "Active mode")
        card.addView(activeModeRow)

        challengeBanner = AppCompatTextView(ctx).apply {
            visibility = View.GONE
            setTextIsSelectable(true)
        }
        CrestUi.styleBanner(challengeBanner, CrestBadgeTone.WARNING)
        card.addView(challengeBanner, CrestUi.childParams(ctx, topDp = 10))

        noticeBanner = AppCompatTextView(ctx).apply {
            visibility = View.GONE
            setTextIsSelectable(true)
        }
        CrestUi.styleBanner(noticeBanner, CrestBadgeTone.ERROR)
        card.addView(noticeBanner, CrestUi.childParams(ctx, topDp = 10))

        testButton = CrestUi.button(ctx, "Test Connection", CrestButtonStyle.PRIMARY) {
            runConnectionTest()
        }
        card.addView(testButton, CrestUi.childParams(ctx, topDp = 12))
        card.addView(CrestUi.bodyText(
            ctx,
            "Sends one normal HTTPS request. A successful website-browser session does not count " +
                "as a successful connection test.",
            11.5f
        ).apply {
            setPadding(0, CrestUi.dp(ctx, 9), 0, 0)
            alpha = 0.9f
        })
        content.addView(card)
    }

    private fun buildAuthorizedApiSection(ctx: Context, content: LinearLayout) {
        content.addView(CrestUi.sectionLabel(ctx, "Authorized API"))
        val existing = CrestSettings.readCredentials()
        apiCard = CrestExpandableCard(ctx, "Authorized API", startExpanded = false, cardStyle = true)
        apiCard.body.addView(CrestUi.bodyText(
            ctx,
            "Optional website-owner-authorized JSON API. Credentials are sent only to this HTTPS origin " +
                "and are never attached to the original website or cross-origin redirects. API endpoint " +
                "paths and schema are not implemented yet; saving a base URL switches Crest to the " +
                "unconfigured API mode rather than falling back to the original HTML source.",
            12f
        ))

        apiUrlField = CrestInputField(
            ctx,
            label = "API Base URL",
            hint = "https://api.example.com",
            initialValue = existing.apiBaseUrl.orEmpty(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        apiKeyField = CrestInputField(
            ctx,
            label = "API Key",
            hint = "Optional API key",
            initialValue = existing.apiKey.orEmpty(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            password = true,
            toggleLabel = "API key"
        )
        tokenField = CrestInputField(
            ctx,
            label = "Bearer Token",
            hint = "Optional Bearer token",
            initialValue = existing.bearerToken.orEmpty(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            password = true,
            toggleLabel = "Bearer token"
        )
        apiCard.body.addView(apiUrlField, CrestUi.childParams(ctx, topDp = 12, bottomDp = 10))
        apiCard.body.addView(apiKeyField, CrestUi.childParams(ctx, bottomDp = 10))
        apiCard.body.addView(tokenField, CrestUi.childParams(ctx, bottomDp = 10))

        apiFormError = AppCompatTextView(ctx).apply { visibility = View.GONE }
        CrestUi.styleBanner(apiFormError, CrestBadgeTone.ERROR)
        apiCard.body.addView(apiFormError, CrestUi.childParams(ctx, bottomDp = 10))

        apiCard.body.addView(CrestUi.bodyText(
            ctx,
            "HTTPS is required for the API base URL. Credentials are stored in app-private " +
                "SharedPreferences (not encrypted or hardware-backed) and are never logged, shown in " +
                "diagnostics, or sent to the original website. Do not enter Cloudflare clearance cookies.",
            11.5f
        ).apply { alpha = 0.9f })

        val saveButton = CrestUi.button(ctx, "Save Configuration", CrestButtonStyle.PRIMARY) {
            saveApiConfiguration()
        }
        apiCard.body.addView(saveButton, CrestUi.childParams(ctx, topDp = 12))
        val clearButton = CrestUi.button(ctx, "Clear Configuration", CrestButtonStyle.DANGER) {
            confirmClearApiConfiguration()
        }
        apiCard.body.addView(clearButton, CrestUi.childParams(ctx, topDp = 8))
        content.addView(apiCard)
    }

    private fun buildDiagnosticsSection(ctx: Context, content: LinearLayout) {
        content.addView(CrestUi.sectionLabel(ctx, "Diagnostics"))
        val card = CrestUi.card(ctx)
        card.addView(CrestUi.actionRow(
            ctx,
            title = "Test Connection",
            subtitle = "Send one normal HTTPS request with the current values."
        ) { runConnectionTest() })
        card.addView(CrestUi.divider(ctx, 4, 4))
        card.addView(CrestUi.actionRow(
            ctx,
            title = "Copy Diagnostics",
            subtitle = "Copy sanitized connection details to the clipboard."
        ) { copyDiagnostics() })
        card.addView(CrestUi.divider(ctx, 4, 2))

        detailsExpandable = CrestExpandableCard(
            ctx,
            "Technical Details",
            startExpanded = false,
            cardStyle = false
        )
        detailsText = CrestUi.codePanel(ctx)
        detailsExpandable.body.addView(detailsText, CrestUi.childParams(ctx, topDp = 8))
        card.addView(detailsExpandable)
        content.addView(card)
    }

    private fun buildImportedPagesSection(ctx: Context, content: LinearLayout) {
        content.addView(CrestUi.sectionLabel(ctx, "Imported Pages"))
        val card = CrestUi.card(ctx)

        storedCountRow = CrestInfoRow(ctx, "Stored snapshots")
        importedLastPageRow = CrestInfoRow(ctx, "Last imported page")
        importedTypeRow = CrestInfoRow(ctx, "Page type")
        importedCardsRow = CrestInfoRow(ctx, "Video-card count")
        importedTimeRow = CrestInfoRow(ctx, "Import timestamp")
        importedExpiryRow = CrestInfoRow(ctx, "Snapshot expiry")

        card.addView(storedCountRow)
        card.addView(CrestUi.divider(ctx, 4, 2))
        card.addView(importedLastPageRow)
        card.addView(importedTypeRow)
        card.addView(importedCardsRow)
        card.addView(importedTimeRow)
        card.addView(importedExpiryRow)
        card.addView(CrestUi.divider(ctx, 8, 12))

        val viewButton = CrestUi.button(ctx, "View Saved Page Summaries", CrestButtonStyle.SECONDARY) {
            viewSavedPageSummaries()
        }
        card.addView(viewButton, CrestUi.childParams(ctx))
        val clearImportedButton = CrestUi.button(ctx, "Clear Imported Pages", CrestButtonStyle.DANGER) {
            confirmClearImportedPages()
        }
        card.addView(clearImportedButton, CrestUi.childParams(ctx, topDp = 8))
        card.addView(CrestUi.bodyText(
            ctx,
            "Snapshots live in app-private files and expire 24 hours after import (maximum " +
                "${ImportedPagesStore.MAX_SNAPSHOTS} pages). Snapshot HTML is never shown in Settings, " +
                "diagnostics, or logs.",
            11.5f
        ).apply {
            setPadding(0, CrestUi.dp(ctx, 10), 0, 0)
            alpha = 0.9f
        })
        content.addView(card)
    }

    private fun buildDangerZoneSection(ctx: Context, content: LinearLayout) {
        content.addView(CrestUi.sectionLabel(ctx, "Danger Zone"))
        val card = CrestUi.card(ctx, strokeColor = CrestUi.blend(CrestPalette.Error, CrestPalette.Card, 0.40f))
        card.addView(CrestUi.bodyText(
            ctx,
            "Destructive actions. Each asks for confirmation. Browser cookies and local storage are never touched.",
            12f
        ))
        card.addView(CrestUi.divider(ctx, 8, 4))
        card.addView(CrestUi.actionRow(
            ctx,
            title = "Clear API configuration",
            subtitle = "Removes the saved API base URL, API key, and Bearer token.",
            destructive = true
        ) { confirmClearApiConfiguration() })
        card.addView(CrestUi.divider(ctx, 2, 2))
        card.addView(CrestUi.actionRow(
            ctx,
            title = "Clear imported pages",
            subtitle = "Removes all imported page snapshots from app-private storage.",
            destructive = true
        ) { confirmClearImportedPages() })
        card.addView(CrestUi.divider(ctx, 2, 2))
        card.addView(CrestUi.actionRow(
            ctx,
            title = "Reset Crest settings",
            subtitle = "Clears API configuration and last diagnostics. Imported pages are kept.",
            destructive = true
        ) { confirmResetSettings() })
        content.addView(card)
    }

    // ---------------------------------------------------------------------
    // Binding / refresh
    // ---------------------------------------------------------------------

    private fun refreshSnapshots() {
        uiScope.launch {
            val loaded = withContext(Dispatchers.IO) { CrestImportedPages.list() }
            if (view == null) return@launch
            snapshots = loaded
            val now = System.currentTimeMillis()
            bindBrowser(now)
            bindImportedPages(now)
            bindConnection()
            bindDiagnostics(now)
        }
    }

    private fun bindBrowser(now: Long) {
        browserBadge.bind(CrestSettingsStatus.browserBadge(available = true))
        val autoImportOn = CrestSettings.isAutoImportHomepageEnabled()
        if (::autoImportSwitch.isInitialized && autoImportSwitch.isChecked != autoImportOn) {
            autoImportSwitch.isChecked = autoImportOn
        }
        browserReadinessText.text = buildString {
            append("The visible browser is available for manual verification and page import.")
            append(
                if (autoImportOn) {
                    " Automatic homepage import is enabled: after manual verification, the root " +
                        "homepage listing is imported once its card count is stable."
                } else {
                    " Automatic homepage import is disabled: use Import Current Page in the browser."
                }
            )
            append(" Browser readiness is separate from Crest's normal HTTP connection and is never shown as Connected.")
        }
        val last = snapshots.firstOrNull()
        if (last == null) {
            browserLastPageRow.setValue("No page imported yet", muted = true)
            browserUrlRow.setValue("—", muted = true)
            browserTypeRow.setValue("—", muted = true)
            browserCardsRow.setValue("0", muted = true)
            browserTimeRow.setValue("—", muted = true)
        } else {
            browserLastPageRow.setValue(last.title.ifBlank { "(untitled)" })
            browserUrlRow.setValue(CrestAccessDiagnostics.redactSecrets(last.url))
            browserTypeRow.setValue(last.pageType?.displayName ?: "Unidentified page")
            browserCardsRow.setValue(last.cardCount.toString())
            browserTimeRow.setValue(
                "${ImportedPagesStore.formatTimestamp(last.importedAtMillis)} · " +
                    CrestSettingsStatus.remainingExpiryLabel(last.importedAtMillis, now)
            )
        }
        val homepageWarning = CrestSettingsStatus.detailPageHomepageWarning(last, snapshots)
        if (homepageWarning != null) {
            browserHomepageWarning.text = homepageWarning
            browserHomepageWarning.visibility = View.VISIBLE
        } else {
            browserHomepageWarning.visibility = View.GONE
        }
    }

    private fun bindConnection() {
        val creds = CrestSettings.readCredentials()
        val overview = CrestSettingsStatus.overview(
            credentials = creds,
            lastStatus = lastClassification,
            lastStatusText = lastStatusText,
            snapshotCount = snapshots.size
        )
        htmlStatusRow.bind(overview.htmlSource, overview.htmlSourceSummary)
        snapshotStatusRow.bind(overview.importedSnapshots, overview.snapshotSummary)
        val apiSummary = buildString {
            append(overview.apiSummary)
            apiTestSummary?.takeIf { it.isNotBlank() }?.let {
                append(' ')
                append(it)
            }
        }
        apiStatusRow.bind(overview.authorizedApi, apiSummary)
        activeModeRow.setValue("${overview.activeModeLabel}\nTarget: ${overview.activeModeTarget}")
        apiCard.setHeaderBadge(overview.authorizedApi)

        val challengeMessage = overview.challengeMessage
            ?: if (apiChallenge) CrestSettingsStatus.CLOUDFLARE_CHALLENGE_MESSAGE else null
        if (challengeMessage != null) {
            challengeBanner.text = buildString {
                append(challengeMessage)
                append("\nCrest does not bypass Cloudflare challenges. You can still verify manually in the website browser.")
                if (!CrestSettingsStatus.homepageListingAvailable(snapshots)) {
                    append('\n')
                    append(CrestSettingsStatus.HOMEPAGE_MISSING_INSTRUCTION)
                }
            }
            challengeBanner.visibility = View.VISIBLE
        } else {
            challengeBanner.visibility = View.GONE
        }

        val notice = connectionNotice ?: overview.recentError
        if (!notice.isNullOrBlank()) {
            noticeBanner.text = notice
            noticeBanner.visibility = View.VISIBLE
        } else {
            noticeBanner.visibility = View.GONE
        }

        testButton.isEnabled = !isTesting
        testButton.alpha = if (isTesting) 0.65f else 1f
        testButton.text = if (isTesting) "Testing connection…" else "TEST CONNECTION"
    }

    private fun bindDiagnostics(now: Long = System.currentTimeMillis()) {
        detailsText.text = buildDiagnosticsText(now)
    }

    private fun bindImportedPages(now: Long) {
        storedCountRow.setValue(
            "${snapshots.size} of ${ImportedPagesStore.MAX_SNAPSHOTS}"
        )
        val last = snapshots.firstOrNull()
        if (last == null) {
            importedLastPageRow.setValue("No snapshots stored", muted = true)
            importedTypeRow.setValue("—", muted = true)
            importedCardsRow.setValue("0", muted = true)
            importedTimeRow.setValue("—", muted = true)
            importedExpiryRow.setValue(
                "Snapshots expire 24 hours after import",
                muted = true
            )
        } else {
            importedLastPageRow.setValue(last.title.ifBlank { "(untitled)" })
            importedTypeRow.setValue(last.pageType?.displayName ?: "Unidentified page")
            importedCardsRow.setValue(last.cardCount.toString())
            importedTimeRow.setValue(ImportedPagesStore.formatTimestamp(last.importedAtMillis))
            val expiresAt = last.importedAtMillis + ImportedPagesStore.EXPIRATION_MILLIS
            importedExpiryRow.setValue(
                "${ImportedPagesStore.formatTimestamp(expiresAt)} · " +
                    CrestSettingsStatus.remainingExpiryLabel(last.importedAtMillis, now) +
                    " (24 hours after import)"
            )
        }
    }

    private fun buildDiagnosticsText(nowMillis: Long = System.currentTimeMillis()): String {
        val traffic = latestTraffic?.takeIf { it.isNotBlank() }
        val safeStatus = CrestAccessDiagnostics.redactSecrets(lastStatusText)
        return buildString {
            if (traffic != null) {
                append(traffic)
            } else {
                append("No sanitized traffic diagnostic available yet.\n")
                append("Last status: ").append(safeStatus)
            }
            append("\n\n")
            append(CrestSettingsStatus.snapshotTechnicalDetails(snapshots.firstOrNull(), nowMillis))
        }
    }

    // ---------------------------------------------------------------------
    // Browser
    // ---------------------------------------------------------------------

    private fun attachToExistingBrowser() {
        val existing = parentFragmentManager.findFragmentByTag(CrestWebsiteWebViewDialog.TAG)
            as? CrestWebsiteWebViewDialog
        if (existing != null && existing.dialog?.isShowing == true) {
            CrestWebsiteWebViewDialog.attachCallbacks(existing) { onBrowserChanged() }
        }
    }

    private fun onBrowserChanged() {
        if (view != null) refreshSnapshots()
    }

    private fun openWebsiteBrowser(openHomepage: Boolean = false) {
        val manager = parentFragmentManager
        val existing = manager.findFragmentByTag(CrestWebsiteWebViewDialog.TAG)
            as? CrestWebsiteWebViewDialog
        if (existing != null && existing.dialog?.isShowing == true) {
            // Reuse the open browser instance and preserve its browsing state.
            CrestWebsiteWebViewDialog.attachCallbacks(existing) { onBrowserChanged() }
            if (openHomepage) {
                // Navigate the same WebView to the homepage (back history is preserved).
                existing.openHomepage()
            } else {
                Toast.makeText(
                    requireContext().applicationContext,
                    "Website browser is already open",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        if (manager.isStateSaved) return
        val dialog = CrestWebsiteWebViewDialog.create(
            if (openHomepage) ImportedPagesStore.SITE_HOME_URL else null
        ).apply {
            onSnapshotChanged = { onBrowserChanged() }
            onDialogDismissed = { onBrowserChanged() }
        }
        dialog.show(manager, CrestWebsiteWebViewDialog.TAG)
    }

    // ---------------------------------------------------------------------
    // Connection test
    // ---------------------------------------------------------------------

    private fun runConnectionTest() {
        if (isTesting) return
        val apiUrl = apiUrlField.text().trim().takeIf { it.isNotEmpty() }
        if (apiUrl != null && !CrestNetwork.isValidHttpsUrl(apiUrl)) {
            val message = "Authorized API base URL must be a valid HTTPS URL without embedded " +
                "credentials. No credentials were sent."
            apiUrlField.setError(message)
            apiCard.setExpanded(true)
            connectionNotice = message
            bindConnection()
            return
        }

        apiUrlField.setError(null)
        apiFormError.visibility = View.GONE
        connectionNotice = null
        isTesting = true
        bindConnection()

        val targetUrl = apiUrl ?: CrestProvider.DEFAULT_MAIN_URL
        val testedMode = if (apiUrl != null) "Authorized API Source" else "Original HTML Source"
        val typedApiKey = apiKeyField.text().trim().takeIf { it.isNotEmpty() }
        val typedToken = tokenField.text().trim().takeIf { it.isNotEmpty() }

        // Use the currently typed values for this one-off test without persisting secrets.
        val testNetwork = CrestNetwork(
            transport = CloudStreamHttpTransport,
            timeoutSeconds = CrestNetwork.DEFAULT_TIMEOUT_SECONDS,
            credentialsProvider = {
                AuthorizedCredentials(
                    apiBaseUrl = apiUrl,
                    apiKey = typedApiKey,
                    bearerToken = typedToken
                )
            }
        )
        uiScope.launch {
            val diagnostic = withContext(Dispatchers.IO) {
                testNetwork.testConnection(targetUrl)
            }
            if (view == null) return@launch
            isTesting = false
            val safeTarget = CrestAccessDiagnostics.redactSecrets(targetUrl)
            val safeMessage = CrestAccessDiagnostics.redactSecrets(diagnostic.message)
            if (apiUrl == null) {
                CrestSettings.setLastStatus(diagnostic)
                latestTraffic = diagnostic.traffic?.format()
                lastClassification = diagnostic.status
                lastStatusText = CrestSettings.getLastStatus()
            } else {
                // Testing a typed API URL does not overwrite the Original HTML source status.
                latestTraffic = diagnostic.traffic?.format()
                apiChallenge = diagnostic.status == AccessStatus.CHALLENGE_PAGE
                apiTestSummary = "Last $testedMode test ($safeTarget): $safeMessage"
            }
            bindConnection()
            bindDiagnostics()
        }
    }

    private fun copyDiagnostics() {
        val ctx = context ?: return
        val sanitized = buildDiagnosticsText()
        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Crest Diagnostics", sanitized))
            Toast.makeText(ctx.applicationContext, "Diagnostics copied", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(ctx.applicationContext, "Clipboard unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------------
    // Authorized API
    // ---------------------------------------------------------------------

    private fun clearApiFieldErrors() {
        apiUrlField.setError(null)
        apiKeyField.setError(null)
        tokenField.setError(null)
        apiFormError.visibility = View.GONE
    }

    private fun saveApiConfiguration() {
        val ctx = context ?: return
        apiFormError.visibility = View.GONE
        val error = CrestSettings.saveCredentials(
            apiBaseUrl = apiUrlField.text(),
            apiKey = apiKeyField.text(),
            bearerToken = tokenField.text()
        )
        if (error != null) {
            CrestUi.styleBanner(apiFormError, CrestBadgeTone.ERROR)
            apiFormError.text = error
            apiFormError.visibility = View.VISIBLE
            apiCard.setExpanded(true)
            if (error.contains("HTTPS", ignoreCase = true) ||
                error.contains("base URL", ignoreCase = true)
            ) {
                apiUrlField.setError(error)
                apiUrlField.focusInput()
            } else if (error.contains("Cloudflare", ignoreCase = true)) {
                apiKeyField.setError(error)
            }
            return
        }
        clearApiFieldErrors()
        apiTestSummary = null
        apiChallenge = false
        connectionNotice = null
        bindConnection()
        Toast.makeText(ctx.applicationContext, "Crest settings saved", Toast.LENGTH_SHORT).show()
    }

    private fun confirmClearApiConfiguration() {
        val ctx = context ?: return
        CrestUi.confirm(
            ctx,
            title = "Clear API configuration?",
            message = "This removes the saved API base URL, API key, and Bearer token. Imported page " +
                "snapshots and the last diagnostics are not affected. Active mode reverts to " +
                "Original HTML Source.",
            confirmLabel = "Clear",
            destructive = true
        ) {
            CrestSettings.clearCredentials()
            apiUrlField.setText("")
            apiKeyField.setText("")
            tokenField.setText("")
            clearApiFieldErrors()
            apiTestSummary = null
            apiChallenge = false
            connectionNotice = null
            bindConnection()
            Toast.makeText(ctx.applicationContext, "API configuration cleared", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmResetSettings() {
        val ctx = context ?: return
        CrestUi.confirm(
            ctx,
            title = "Reset Crest settings?",
            message = "This clears the saved API base URL, API key, Bearer token, and last diagnostics, " +
                "reverting to Original HTML Source and re-enabling automatic homepage import. " +
                "Imported page snapshots are kept and must be cleared separately. Browser cookies and " +
                "storage are not touched.",
            confirmLabel = "Reset",
            destructive = true
        ) {
            CrestSettings.clear()
            apiUrlField.setText("")
            apiKeyField.setText("")
            tokenField.setText("")
            clearApiFieldErrors()
            apiTestSummary = null
            apiChallenge = false
            connectionNotice = null
            latestTraffic = null
            lastClassification = null
            lastStatusText = CrestSettings.getLastStatus()
            detailsExpandable.setExpanded(false, animate = false)
            bindConnection()
            bindDiagnostics()
            Toast.makeText(ctx.applicationContext, "Crest settings reset", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------------
    // Imported pages
    // ---------------------------------------------------------------------

    private fun confirmClearImportedPages() {
        val ctx = context ?: return
        CrestUi.confirm(
            ctx,
            title = "Clear imported pages?",
            message = "This removes all user-imported page snapshots stored by Crest. Saved API settings " +
                "and last diagnostics are not affected. The website browser's own cookies and storage " +
                "are not touched.",
            confirmLabel = "Clear",
            destructive = true
        ) {
            uiScope.launch {
                withContext(Dispatchers.IO) { CrestImportedPages.clear() }
                if (view == null) return@launch
                refreshSnapshots()
                Toast.makeText(ctx.applicationContext, "Imported pages cleared", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun viewSavedPageSummaries() {
        val ctx = context ?: return
        uiScope.launch {
            val loaded = withContext(Dispatchers.IO) { CrestImportedPages.list() }
            if (view == null) return@launch
            snapshots = loaded
            val now = System.currentTimeMillis()
            bindBrowser(now)
            bindImportedPages(now)
            bindConnection()
            bindDiagnostics(now)

            val listContainer = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    CrestUi.dp(ctx, 20),
                    CrestUi.dp(ctx, 8),
                    CrestUi.dp(ctx, 20),
                    CrestUi.dp(ctx, 8)
                )
            }
            if (loaded.isEmpty()) {
                listContainer.addView(CrestUi.bodyText(
                    ctx,
                    "No imported page snapshots are stored. Open the website browser, wait for a page " +
                        "to finish loading, and press Import Current Page.",
                    13f
                ))
            } else {
                for (summary in loaded) {
                    val item = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = CrestUi.rounded(ctx, CrestPalette.Elevated, 12, CrestPalette.Border, 1f)
                        setPadding(
                            CrestUi.dp(ctx, 12),
                            CrestUi.dp(ctx, 11),
                            CrestUi.dp(ctx, 12),
                            CrestUi.dp(ctx, 11)
                        )
                    }
                    item.addView(CrestUi.titleText(ctx, summary.title.ifBlank { "(untitled)" }, 13.5f))
                    item.addView(CrestUi.bodyText(
                        ctx,
                        "${summary.pageType?.displayName ?: "Unidentified page"} · " +
                            "${summary.cardCount} video cards",
                        12f
                    ).apply { setPadding(0, CrestUi.dp(ctx, 4), 0, 0) })
                    item.addView(CrestUi.bodyText(
                        ctx,
                        "Imported ${ImportedPagesStore.formatTimestamp(summary.importedAtMillis)} · " +
                            CrestSettingsStatus.remainingExpiryLabel(summary.importedAtMillis, now),
                        11.5f
                    ).apply { setPadding(0, CrestUi.dp(ctx, 4), 0, 0) })
                    item.addView(CrestUi.bodyText(
                        ctx,
                        CrestAccessDiagnostics.redactSecrets(summary.url),
                        11.5f,
                        CrestPalette.Accent
                    ).apply {
                        setPadding(0, CrestUi.dp(ctx, 4), 0, 0)
                        setTextIsSelectable(true)
                    })
                    listContainer.addView(
                        item,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            bottomMargin = CrestUi.dp(ctx, 8)
                        }
                    )
                }
            }
            val scroll = ScrollView(ctx).apply { addView(listContainer) }
            AlertDialog.Builder(ctx)
                .setTitle("Saved page summaries")
                .setView(scroll)
                .setPositiveButton("Close", null)
                .show()
        }
    }

    // ---------------------------------------------------------------------
    // Sheet styling
    // ---------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun styleBottomSheet() {
        val dialog = dialog as? BottomSheetDialog ?: return
        val ctx = context ?: return
        val sheetId = resources.getIdentifier("design_bottom_sheet", "id", ctx.packageName)
        val sheet = dialog.findViewById<View>(sheetId) ?: return
        sheet.setBackgroundColor(android.graphics.Color.TRANSPARENT)

        val metrics = resources.displayMetrics
        val maxWidth = CrestUi.dp(ctx, 520)
        val width = min(metrics.widthPixels, maxWidth)
        val height = (metrics.heightPixels * 0.92f).toInt().coerceAtLeast(CrestUi.dp(ctx, 320))
        val lp = sheet.layoutParams
        lp.width = width
        lp.height = height
        if (lp is FrameLayout.LayoutParams) {
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            lp.bottomMargin = 0
        }
        sheet.layoutParams = lp
        sheetRoot?.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )

        dialog.window?.setDimAmount(0.62f)
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        )
        try {
            val behavior = (lp as? CoordinatorLayout.LayoutParams)?.behavior as? BottomSheetBehavior<*>
            behavior?.isHideable = true
            behavior?.skipCollapsed = true
            behavior?.state = BottomSheetBehavior.STATE_EXPANDED
        } catch (_: Throwable) {
            // Host theme may override the sheet behavior; the width/height above still apply.
        }
    }
}
