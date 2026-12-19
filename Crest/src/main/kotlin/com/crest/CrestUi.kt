package com.crest

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatTextView
import java.util.Locale
import kotlin.math.max

/** Design tokens for the Crest Settings sheet. */
object CrestPalette {
    val Sheet: Int = Color.parseColor("#17171B")
    val Card: Int = Color.parseColor("#222229")
    val Elevated: Int = Color.parseColor("#292932")
    val InputBackground: Int = Color.parseColor("#1B1B20")
    val Border: Int = Color.parseColor("#34343D")
    val Handle: Int = Color.parseColor("#4A4A55")
    val PrimaryText: Int = Color.parseColor("#F5F5F7")
    val SecondaryText: Int = Color.parseColor("#9E9EA8")
    val Accent: Int = Color.parseColor("#409CFF")
    val Success: Int = Color.parseColor("#34C759")
    val Warning: Int = Color.parseColor("#F5B942")
    val Error: Int = Color.parseColor("#FF453A")
    val OnAccent: Int = Color.parseColor("#08131F")
}

enum class CrestButtonStyle { PRIMARY, SECONDARY, DANGER }

/** Small reusable view builders and composite widgets for the Settings sheet. */
object CrestUi {
    fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun dpF(ctx: Context, value: Float): Float =
        value * ctx.resources.displayMetrics.density

    fun withAlpha(color: Int, alpha: Float): Int {
        val clamped = alpha.coerceIn(0f, 1f)
        return Color.argb(
            (clamped * 255f + 0.5f).toInt(),
            Color.red(color),
            Color.green(color),
            Color.blue(color)
        )
    }

    /** Composites [foreground] over [background] at [fraction] (0..1). */
    fun blend(foreground: Int, background: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        fun mix(a: Int, b: Int): Int = (a * f + b * (1f - f) + 0.5f).toInt()
        return Color.rgb(
            mix(Color.red(foreground), Color.red(background)),
            mix(Color.green(foreground), Color.green(background)),
            mix(Color.blue(foreground), Color.blue(background))
        )
    }

    fun rounded(
        ctx: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Float = 1f
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        cornerRadius = dpF(ctx, radiusDp.toFloat())
        if (strokeColor != null && strokeWidthDp > 0f) {
            setStroke(max(1, dp(ctx, strokeWidthDp.toInt().coerceAtLeast(1))), strokeColor)
        }
    }

    fun topRounded(
        ctx: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        val r = dpF(ctx, radiusDp.toFloat())
        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        if (strokeColor != null) {
            setStroke(max(1, dp(ctx, 1)), strokeColor)
        }
    }

    private fun rippled(content: Drawable, rippleColor: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(rippleColor), content, null)

    /** Background with a visible blue focus ring for Android TV / keyboard navigation. */
    fun focusableBackground(
        ctx: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Float = 1f,
        focusStrokeColor: Int = CrestPalette.Accent,
        rippleColor: Int = withAlpha(CrestPalette.Accent, 0.16f)
    ): Drawable {
        val states = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                rounded(ctx, fillColor, radiusDp, focusStrokeColor, max(2f, strokeWidthDp + 1f))
            )
            addState(
                intArrayOf(-android.R.attr.state_enabled),
                rounded(ctx, fillColor, radiusDp, strokeColor, strokeWidthDp)
            )
            addState(
                android.util.StateSet.WILD_CARD,
                rounded(ctx, fillColor, radiusDp, strokeColor, strokeWidthDp)
            )
        }
        return rippled(states, rippleColor)
    }

    fun focusableRipple(
        ctx: Context,
        radiusDp: Int = 12,
        rippleColor: Int = withAlpha(CrestPalette.Accent, 0.16f),
        focusedFill: Int = withAlpha(CrestPalette.Accent, 0.10f)
    ): Drawable {
        val states = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                rounded(ctx, focusedFill, radiusDp, CrestPalette.Accent, 2f)
            )
            addState(
                android.util.StateSet.WILD_CARD,
                rounded(ctx, Color.TRANSPARENT, radiusDp)
            )
        }
        return rippled(states, rippleColor)
    }

    fun card(
        ctx: Context,
        strokeColor: Int = CrestPalette.Border,
        paddingDp: Int = 16
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(ctx, CrestPalette.Card, 18, strokeColor, 1f)
        val p = dp(ctx, paddingDp)
        setPadding(p, p, p, p)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(ctx, 12)
        }
    }

    fun sectionLabel(ctx: Context, text: String): AppCompatTextView =
        AppCompatTextView(ctx).apply {
            this.text = text.uppercase(Locale.US)
            textSize = 11f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.10f
            setTextColor(CrestPalette.SecondaryText)
            includeFontPadding = false
            setPadding(dp(ctx, 4), dp(ctx, 14), dp(ctx, 4), dp(ctx, 8))
        }

    fun titleText(
        ctx: Context,
        text: String,
        sizeSp: Float = 22f,
        color: Int = CrestPalette.PrimaryText
    ): AppCompatTextView = AppCompatTextView(ctx).apply {
        this.text = text
        textSize = sizeSp
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(color)
        includeFontPadding = false
        setLineSpacing(0f, 1.1f)
    }

    fun bodyText(
        ctx: Context,
        text: String,
        sizeSp: Float = 13f,
        color: Int = CrestPalette.SecondaryText
    ): AppCompatTextView = AppCompatTextView(ctx).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        includeFontPadding = false
        setLineSpacing(0f, 1.25f)
    }

    fun divider(ctx: Context, topDp: Int = 10, bottomDp: Int = 10): View =
        View(ctx).apply {
            setBackgroundColor(CrestPalette.Border)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                max(1, dp(ctx, 1))
            ).apply {
                topMargin = dp(ctx, topDp)
                bottomMargin = dp(ctx, bottomDp)
            }
        }

    fun childParams(
        ctx: Context,
        topDp: Int = 0,
        bottomDp: Int = 0,
        width: Int = LinearLayout.LayoutParams.MATCH_PARENT,
        height: Int = LinearLayout.LayoutParams.WRAP_CONTENT,
        weight: Float = 0f
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(width, height, weight).apply {
        topMargin = dp(ctx, topDp)
        bottomMargin = dp(ctx, bottomDp)
    }

    fun button(
        ctx: Context,
        text: String,
        style: CrestButtonStyle = CrestButtonStyle.PRIMARY,
        onClick: () -> Unit
    ): AppCompatButton {
        val fill: Int
        val stroke: Int?
        val textColor: Int
        val focusStroke: Int
        when (style) {
            CrestButtonStyle.PRIMARY -> {
                fill = CrestPalette.Accent
                stroke = null
                textColor = CrestPalette.OnAccent
                focusStroke = CrestPalette.PrimaryText
            }
            CrestButtonStyle.SECONDARY -> {
                fill = CrestPalette.Elevated
                stroke = CrestPalette.Border
                textColor = CrestPalette.PrimaryText
                focusStroke = CrestPalette.Accent
            }
            CrestButtonStyle.DANGER -> {
                fill = blend(CrestPalette.Error, CrestPalette.Elevated, 0.16f)
                stroke = blend(CrestPalette.Error, CrestPalette.Elevated, 0.45f)
                textColor = blend(CrestPalette.Error, Color.WHITE, 0.12f)
                focusStroke = CrestPalette.Error
            }
        }
        return AppCompatButton(ctx).apply {
            this.text = text.uppercase(Locale.US)
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.03f
            setTextColor(textColor)
            includeFontPadding = false
            minHeight = dp(ctx, 48)
            minimumHeight = dp(ctx, 48)
            minWidth = dp(ctx, 64)
            setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12))
            gravity = Gravity.CENTER
            background = focusableBackground(
                ctx = ctx,
                fillColor = fill,
                radiusDp = 14,
                strokeColor = stroke,
                strokeWidthDp = 1f,
                focusStrokeColor = focusStroke,
                rippleColor = withAlpha(Color.WHITE, 0.22f)
            )
            stateListAnimator = null
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    /** Tinted, rounded banner used for the Cloudflare note, errors, and inline messages. */
    fun styleBanner(view: AppCompatTextView, tone: CrestBadgeTone) {
        val color = toneColor(tone)
        view.textSize = 12.5f
        view.setLineSpacing(0f, 1.25f)
        view.includeFontPadding = false
        view.setPadding(dp(view.context, 12), dp(view.context, 10), dp(view.context, 12), dp(view.context, 10))
        if (tone == CrestBadgeTone.NEUTRAL) {
            view.setBackgroundColor(Color.TRANSPARENT)
        } else {
            view.background = rounded(
                view.context,
                blend(color, CrestPalette.Card, 0.14f),
                12,
                blend(color, CrestPalette.Card, 0.42f),
                1f
            )
        }
        view.setTextColor(color)
    }

    fun toneColor(tone: CrestBadgeTone): Int = when (tone) {
        CrestBadgeTone.SUCCESS -> CrestPalette.Success
        CrestBadgeTone.WARNING -> CrestPalette.Warning
        CrestBadgeTone.ERROR -> CrestPalette.Error
        CrestBadgeTone.INFO -> CrestPalette.Accent
        CrestBadgeTone.NEUTRAL -> CrestPalette.SecondaryText
    }

    fun codePanel(ctx: Context): AppCompatTextView = AppCompatTextView(ctx).apply {
        typeface = Typeface.MONOSPACE
        textSize = 11.5f
        setTextColor(CrestPalette.SecondaryText)
        setLineSpacing(0f, 1.2f)
        includeFontPadding = false
        setTextIsSelectable(true)
        setPadding(dp(ctx, 12), dp(ctx, 12), dp(ctx, 12), dp(ctx, 12))
        background = rounded(ctx, CrestPalette.InputBackground, 12, CrestPalette.Border, 1f)
    }

    fun infoText(ctx: Context, label: String, value: String): AppCompatTextView =
        AppCompatTextView(ctx).apply {
            text = "$label: $value"
            textSize = 12f
            setTextColor(CrestPalette.SecondaryText)
            includeFontPadding = false
            setLineSpacing(0f, 1.25f)
        }

    fun confirm(
        ctx: Context,
        title: String,
        message: String,
        confirmLabel: String,
        destructive: Boolean,
        onConfirm: () -> Unit
    ) {
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(confirmLabel) { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
                if (destructive) CrestPalette.Error else CrestPalette.Accent
            )
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(CrestPalette.SecondaryText)
        }
        dialog.show()
    }

    /**
     * Modern action row (title + subtitle + trailing chevron) used in Diagnostics, Imported
     * Pages, and Danger Zone sections.
     */
    fun actionRow(
        ctx: Context,
        title: String,
        subtitle: String,
        destructive: Boolean = false,
        trailingText: String = "›",
        onClick: () -> Unit
    ): LinearLayout {
        val titleColor = if (destructive) CrestPalette.Error else CrestPalette.PrimaryText
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, 48)
            setPadding(dp(ctx, 8), dp(ctx, 10), dp(ctx, 8), dp(ctx, 10))
            background = focusableRipple(
                ctx = ctx,
                radiusDp = 12,
                rippleColor = withAlpha(if (destructive) CrestPalette.Error else CrestPalette.Accent, 0.14f),
                focusedFill = withAlpha(
                    if (destructive) CrestPalette.Error else CrestPalette.Accent,
                    0.10f
                )
            )
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
        }
        val textColumn = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleView = AppCompatTextView(ctx).apply {
            text = title
            textSize = 13.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(titleColor)
            includeFontPadding = false
        }
        val subtitleView = AppCompatTextView(ctx).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(CrestPalette.SecondaryText)
            includeFontPadding = false
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(ctx, 3), 0, 0)
        }
        textColumn.addView(titleView)
        textColumn.addView(subtitleView)
        row.addView(
            textColumn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (trailingText.isNotEmpty()) {
            val trailing = AppCompatTextView(ctx).apply {
                text = trailingText
                textSize = 19f
                setTextColor(if (destructive) CrestPalette.Error else CrestPalette.Accent)
                includeFontPadding = false
                gravity = Gravity.CENTER
                setPadding(dp(ctx, 8), 0, dp(ctx, 4), 0)
            }
            row.addView(trailing)
        }
        row.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        return row
    }

    fun addStacked(parent: LinearLayout, child: View, topDp: Int = 0, bottomDp: Int = 0) {
        parent.addView(child, childParams(parent.context, topDp = topDp, bottomDp = bottomDp))
    }
}

/** Rounded pill badge; call [bind] to update label/tone without rebuilding views. */
class CrestBadgeView(ctx: Context) : AppCompatTextView(ctx) {
    init {
        textSize = 11f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        includeFontPadding = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        setPadding(CrestUi.dp(ctx, 9), CrestUi.dp(ctx, 4), CrestUi.dp(ctx, 9), CrestUi.dp(ctx, 4))
    }

    fun bind(badge: CrestStatusBadge) {
        text = badge.label
        val tone = CrestUi.toneColor(badge.tone)
        setTextColor(tone)
        val fill: Int
        val stroke: Int
        when (badge.tone) {
            CrestBadgeTone.SUCCESS -> {
                fill = CrestUi.blend(CrestPalette.Success, CrestPalette.Card, 0.16f)
                stroke = CrestUi.blend(CrestPalette.Success, CrestPalette.Card, 0.42f)
            }
            CrestBadgeTone.WARNING -> {
                fill = CrestUi.blend(CrestPalette.Warning, CrestPalette.Card, 0.16f)
                stroke = CrestUi.blend(CrestPalette.Warning, CrestPalette.Card, 0.42f)
            }
            CrestBadgeTone.ERROR -> {
                fill = CrestUi.blend(CrestPalette.Error, CrestPalette.Card, 0.16f)
                stroke = CrestUi.blend(CrestPalette.Error, CrestPalette.Card, 0.42f)
            }
            CrestBadgeTone.INFO -> {
                fill = CrestUi.blend(CrestPalette.Accent, CrestPalette.Card, 0.16f)
                stroke = CrestUi.blend(CrestPalette.Accent, CrestPalette.Card, 0.42f)
            }
            CrestBadgeTone.NEUTRAL -> {
                fill = CrestPalette.Elevated
                stroke = CrestPalette.Border
            }
        }
        background = CrestUi.rounded(context, fill, 100, stroke, 1f)
    }
}

/** A titled connection status row: title, colored pill badge, and explanatory subtitle. */
class CrestStatusRow(ctx: Context, title: String) : LinearLayout(ctx) {
    private val badgeView = CrestBadgeView(ctx)
    private val subtitleView = AppCompatTextView(ctx).apply {
        textSize = 12f
        setTextColor(CrestPalette.SecondaryText)
        includeFontPadding = false
        setLineSpacing(0f, 1.2f)
    }

    init {
        orientation = VERTICAL
        setPadding(0, CrestUi.dp(ctx, 10), 0, CrestUi.dp(ctx, 10))
        val titleView = AppCompatTextView(ctx).apply {
            text = title
            textSize = 13.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(CrestPalette.PrimaryText)
            includeFontPadding = false
        }
        addView(titleView)
        addView(badgeView, CrestUi.childParams(ctx, topDp = 7))
        addView(subtitleView, CrestUi.childParams(ctx, topDp = 7))
    }

    fun bind(badge: CrestStatusBadge, subtitle: String) {
        badgeView.bind(badge)
        subtitleView.text = subtitle
        subtitleView.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
    }
}

/** Label/value row used for browser, snapshot, and active-mode details. */
class CrestInfoRow(ctx: Context, label: String) : LinearLayout(ctx) {
    val valueView: AppCompatTextView = AppCompatTextView(ctx).apply {
        textSize = 13f
        setTextColor(CrestPalette.PrimaryText)
        includeFontPadding = false
        setLineSpacing(0f, 1.22f)
    }

    init {
        orientation = VERTICAL
        setPadding(0, CrestUi.dp(ctx, 6), 0, CrestUi.dp(ctx, 6))
        val labelView = AppCompatTextView(ctx).apply {
            text = label.uppercase(Locale.US)
            textSize = 10f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.07f
            setTextColor(CrestPalette.SecondaryText)
            includeFontPadding = false
        }
        addView(labelView)
        addView(valueView, CrestUi.childParams(ctx, topDp = 4))
    }

    fun setValue(text: String, muted: Boolean = false) {
        valueView.text = text.ifBlank { "—" }
        valueView.setTextColor(if (muted) CrestPalette.SecondaryText else CrestPalette.PrimaryText)
    }
}

/**
 * Rounded elevated text field with label, optional password show/hide toggle, HTTPS hint,
 * focus ring, and inline error message.
 */
class CrestInputField(
    ctx: Context,
    label: String,
    hint: String,
    initialValue: String,
    inputType: Int = InputType.TYPE_CLASS_TEXT,
    private val password: Boolean = false,
    toggleLabel: String = "credential"
) : LinearLayout(ctx) {
    val editText: AppCompatEditText
    private val errorView: AppCompatTextView
    private val toggleView: AppCompatTextView?
    private val toggleLabelText: String = toggleLabel
    private var showPassword = false
    private var hasError = false

    init {
        orientation = VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = CrestUi.dp(ctx, 10)
        }

        editText = AppCompatEditText(ctx).apply {
            this.hint = hint
            setHintTextColor(CrestPalette.SecondaryText)
            setTextColor(CrestPalette.PrimaryText)
            textSize = 14f
            includeFontPadding = false
            setSingleLine(true)
            this.inputType = inputType
            setBackground(null)
            setPadding(0, CrestUi.dp(ctx, 10), 0, CrestUi.dp(ctx, 10))
            setText(initialValue)
        }

        errorView = AppCompatTextView(ctx).apply {
            textSize = 11.5f
            setTextColor(CrestPalette.Error)
            includeFontPadding = false
            setLineSpacing(0f, 1.2f)
            setPadding(CrestUi.dp(ctx, 12), CrestUi.dp(ctx, 6), CrestUi.dp(ctx, 12), 0)
            visibility = View.GONE
        }

        val labelView = AppCompatTextView(ctx).apply {
            text = label.uppercase(Locale.US)
            textSize = 10.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(CrestPalette.SecondaryText)
            includeFontPadding = false
            setPadding(CrestUi.dp(ctx, 12), CrestUi.dp(ctx, 10), CrestUi.dp(ctx, 12), 0)
        }

        val row = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CrestUi.dp(ctx, 12), 0, CrestUi.dp(ctx, 6), 0)
        }
        row.addView(editText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        toggleView = if (password) {
            AppCompatTextView(ctx).apply {
                text = "SHOW"
                textSize = 11f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                letterSpacing = 0.04f
                setTextColor(CrestPalette.Accent)
                includeFontPadding = false
                gravity = Gravity.CENTER
                minWidth = CrestUi.dp(ctx, 52)
                minHeight = CrestUi.dp(ctx, 44)
                setPadding(CrestUi.dp(ctx, 10), CrestUi.dp(ctx, 10), CrestUi.dp(ctx, 10), CrestUi.dp(ctx, 10))
                background = CrestUi.focusableRipple(ctx, radiusDp = 8)
                isFocusable = true
                isClickable = true
                contentDescription = "Show $toggleLabel"
                setOnClickListener { togglePasswordVisibility() }
                setOnFocusChangeListener { _, _ -> updateBackground() }
            }.also { row.addView(it) }
        } else {
            null
        }

        addView(labelView)
        addView(row)
        addView(errorView)

        editText.setOnFocusChangeListener { _, _ -> updateBackground() }
        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (hasError) setError(null)
            }
        })
        if (password) {
            editText.transformationMethod = PasswordTransformationMethod.getInstance()
        }
        updateBackground()
    }

    private fun togglePasswordVisibility() {
        showPassword = !showPassword
        if (showPassword) {
            editText.transformationMethod = null
        } else {
            editText.transformationMethod = PasswordTransformationMethod.getInstance()
        }
        val selection = editText.selectionStart
        toggleView?.text = if (showPassword) "HIDE" else "SHOW"
        toggleView?.contentDescription = if (showPassword) {
            "Hide $toggleLabelText"
        } else {
            "Show $toggleLabelText"
        }
        if (selection >= 0) {
            editText.setSelection(selection.coerceAtMost(editText.text?.length ?: 0))
        }
    }

    private fun updateBackground() {
        val focused = editText.hasFocus() || toggleView?.hasFocus() == true
        val stroke = when {
            hasError -> CrestPalette.Error
            focused -> CrestPalette.Accent
            else -> CrestPalette.Border
        }
        val width = if (focused || hasError) 2f else 1f
        background = CrestUi.rounded(context, CrestPalette.InputBackground, 12, stroke, width)
    }

    fun text(): String = editText.text?.toString().orEmpty()

    fun setText(value: String) {
        editText.setText(value)
        setError(null)
    }

    fun setError(message: String?) {
        hasError = !message.isNullOrBlank()
        if (hasError) {
            errorView.text = message
            errorView.visibility = View.VISIBLE
        } else {
            errorView.text = ""
            errorView.visibility = View.GONE
        }
        updateBackground()
    }

    fun focusInput() {
        editText.requestFocus()
    }
}

/**
 * Collapsible panel with animated chevron. Used for the Authorized API card and the
 * Technical Details section.
 */
class CrestExpandableCard(
    ctx: Context,
    title: String,
    startExpanded: Boolean = false,
    private val cardStyle: Boolean = true
) : LinearLayout(ctx) {
    val body: LinearLayout = LinearLayout(ctx).apply { orientation = VERTICAL }
    private val badgeView = CrestBadgeView(ctx).apply { visibility = View.GONE }
    private val chevron = AppCompatTextView(ctx).apply {
        text = "▾"
        textSize = 16f
        setTextColor(CrestPalette.SecondaryText)
        includeFontPadding = false
        gravity = Gravity.CENTER
        setPadding(CrestUi.dp(ctx, 8), 0, CrestUi.dp(ctx, 2), 0)
    }
    var expanded: Boolean = startExpanded
        private set

    init {
        orientation = VERTICAL
        if (cardStyle) {
            background = CrestUi.rounded(ctx, CrestPalette.Card, 18, CrestPalette.Border, 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = CrestUi.dp(ctx, 12)
            }
        } else {
            background = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val header = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = CrestUi.dp(ctx, 48)
            background = CrestUi.focusableRipple(context, radiusDp = 14)
            isFocusable = true
            isClickable = true
            setOnClickListener { setExpanded(!expanded) }
        }
        if (cardStyle) {
            header.setPadding(CrestUi.dp(ctx, 14), CrestUi.dp(ctx, 8), CrestUi.dp(ctx, 10), CrestUi.dp(ctx, 8))
        } else {
            header.setPadding(CrestUi.dp(ctx, 4), CrestUi.dp(ctx, 6), 0, CrestUi.dp(ctx, 6))
        }
        val titleView = AppCompatTextView(ctx).apply {
            text = title
            textSize = 14f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(CrestPalette.PrimaryText)
            includeFontPadding = false
        }
        header.addView(
            titleView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(
            badgeView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = CrestUi.dp(ctx, 6)
            }
        )
        header.addView(chevron)
        addView(header)

        if (cardStyle) {
            body.setPadding(CrestUi.dp(ctx, 16), 0, CrestUi.dp(ctx, 16), CrestUi.dp(ctx, 16))
        }
        addView(
            body,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        applyExpandedState(animate = false)
    }

    fun setHeaderBadge(badge: CrestStatusBadge?) {
        if (badge == null) {
            badgeView.visibility = View.GONE
        } else {
            badgeView.bind(badge)
            badgeView.visibility = View.VISIBLE
        }
    }

    fun setExpanded(value: Boolean, animate: Boolean = true) {
        if (expanded == value) return
        expanded = value
        applyExpandedState(animate)
    }

    private fun applyExpandedState(animate: Boolean) {
        body.animate().cancel()
        chevron.animate().cancel()
        val targetRotation = if (expanded) 180f else 0f
        if (!animate) {
            body.visibility = if (expanded) View.VISIBLE else View.GONE
            body.alpha = 1f
            chevron.rotation = targetRotation
            return
        }
        if (expanded) {
            body.visibility = View.VISIBLE
            body.alpha = 0f
            body.animate().alpha(1f).setDuration(160L).start()
            chevron.animate().rotation(targetRotation).setDuration(160L).start()
        } else {
            body.animate().alpha(0f).setDuration(120L).withEndAction {
                if (!expanded) body.visibility = View.GONE
            }.start()
            chevron.animate().rotation(targetRotation).setDuration(160L).start()
        }
    }
}
