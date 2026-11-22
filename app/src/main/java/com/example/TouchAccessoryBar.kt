package com.example

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb

/**
 * Single-row, horizontally scrollable accessory key bar aligned with [HubTokens]
 * (`DarkHubColors` / `LightHubColors`) and docked cleanly above the soft keyboard (IME):
 *
 * Groups separated by 1dp vertical hairlines (`key_group_separator`):
 * 1. **Control & Sticky Modifiers**: `Esc`, `Tab`, `Ctrl`, `Alt`, `Shift` (tap = armed `·`, double-tap = locked `•`)
 * 2. **Arrows**: `←`, `↓`, `↑`, `→` (long-press key repeat: 400ms initial delay, 60ms interval)
 * 3. **Navigation**: `Home`, `End`, `PgUp`, `PgDn`
 * 4. **Bash & Code Symbols (23)**: `/`, `-`, `_`, `|`, `~`, `` ` ``, `$`, `&`, `*`, `"`, `'`, `<`, `>`, `[`, `]`, `{`, `}`, `(`, `)`, `\`, `;`, `=`, `:`
 *
 * All buttons enforce >= 48dp touch targets and collapse into a minimal restore chip (`Keys ▴`).
 */
class TouchAccessoryBar(
    context: Context,
    private val onKeyClick: (WebKeyInjector.KeySpec) -> Unit,
    private val onCollapsedChanged: (Boolean) -> Unit
) : LinearLayout(context) {

    private enum class ChipTone { NEUTRAL, MODIFIER, CONTROL }

    private data class Palette(
        val background: Int,
        val surface: Int,
        val field: Int,
        val tonal: Int,
        val outline: Int,
        val text: Int,
        val secondary: Int,
        val accent: Int,
        val onAccent: Int
    ) {
        companion object {
            fun fromHubColors(colors: HubExtendedColors): Palette = Palette(
                background = colors.background.toArgb(),
                surface = colors.surface.toArgb(),
                field = colors.field.toArgb(),
                tonal = colors.tonalContainer.toArgb(),
                outline = colors.outline.toArgb(),
                text = colors.text.toArgb(),
                secondary = colors.secondaryText.toArgb(),
                accent = colors.accent.toArgb(),
                onAccent = colors.onAccent.toArgb()
            )
        }
    }

    companion object {
        const val MIN_CONTENT_HEIGHT_WITH_BAR_DP = 160f
        const val REPEAT_INITIAL_DELAY_MS = 400L
        const val REPEAT_INTERVAL_MS = 60L

        private val DARK_PALETTE = Palette.fromHubColors(DarkHubColors)
        private val LIGHT_PALETTE = Palette.fromHubColors(LightHubColors)

        internal val REPEATABLE_KEY_IDS = setOf("left", "down", "up", "right")

        val GROUP_CONTROL_MODIFIERS: List<WebKeyInjector.KeySpec> = listOf(
            WebKeyInjector.KeySpec("esc", "Esc", "Escape key", "Escape"),
            WebKeyInjector.KeySpec("tab", "Tab", "Tab key", "Tab"),
            WebKeyInjector.KeySpec("ctrl", "Ctrl", "Ctrl modifier", "Control", isModifier = true),
            WebKeyInjector.KeySpec("alt", "Alt", "Alt modifier", "Alt", isModifier = true),
            WebKeyInjector.KeySpec("shift", "Shift", "Shift modifier", "Shift", isModifier = true)
        )

        val GROUP_ARROWS: List<WebKeyInjector.KeySpec> = listOf(
            WebKeyInjector.KeySpec("left", "←", "Left arrow", "ArrowLeft"),
            WebKeyInjector.KeySpec("down", "↓", "Down arrow", "ArrowDown"),
            WebKeyInjector.KeySpec("up", "↑", "Up arrow", "ArrowUp"),
            WebKeyInjector.KeySpec("right", "→", "Right arrow", "ArrowRight")
        )

        val GROUP_NAVIGATION: List<WebKeyInjector.KeySpec> = listOf(
            WebKeyInjector.KeySpec("home", "Home", "Home key", "Home"),
            WebKeyInjector.KeySpec("end", "End", "End key", "End"),
            WebKeyInjector.KeySpec("pgup", "PgUp", "Page Up", "PageUp"),
            WebKeyInjector.KeySpec("pgdn", "PgDn", "Page Down", "PageDown")
        )

        val GROUP_SYMBOLS: List<WebKeyInjector.KeySpec> = listOf(
            WebKeyInjector.KeySpec("slash", "/", "Forward slash", "/"),
            WebKeyInjector.KeySpec("minus", "-", "Hyphen or minus", "-"),
            WebKeyInjector.KeySpec("underscore", "_", "Underscore", "_"),
            WebKeyInjector.KeySpec("pipe", "|", "Pipe operator", "|"),
            WebKeyInjector.KeySpec("tilde", "~", "Tilde", "~"),
            WebKeyInjector.KeySpec("backtick", "`", "Backtick", "`"),
            WebKeyInjector.KeySpec("dollar", "$", "Dollar sign", "$"),
            WebKeyInjector.KeySpec("amp", "&", "Ampersand", "&"),
            WebKeyInjector.KeySpec("asterisk", "*", "Asterisk wildcard", "*"),
            WebKeyInjector.KeySpec("dquote", "\"", "Double quote", "\""),
            WebKeyInjector.KeySpec("squote", "'", "Single quote", "'"),
            WebKeyInjector.KeySpec("lt", "<", "Less than", "<"),
            WebKeyInjector.KeySpec("gt", ">", "Greater than", ">"),
            WebKeyInjector.KeySpec("lbracket", "[", "Open bracket", "["),
            WebKeyInjector.KeySpec("rbracket", "]", "Close bracket", "]"),
            WebKeyInjector.KeySpec("lbrace", "{", "Open brace", "{"),
            WebKeyInjector.KeySpec("rbrace", "}", "Close brace", "}"),
            WebKeyInjector.KeySpec("lparen", "(", "Open parenthesis", "("),
            WebKeyInjector.KeySpec("rparen", ")", "Close parenthesis", ")"),
            WebKeyInjector.KeySpec("backslash", "\\", "Backslash", "\\"),
            WebKeyInjector.KeySpec("semicolon", ";", "Semicolon", ";"),
            WebKeyInjector.KeySpec("equals", "=", "Equals sign", "="),
            WebKeyInjector.KeySpec("colon", ":", "Colon", ":")
        )

        val MODIFIER_KEYS: List<WebKeyInjector.KeySpec> = GROUP_CONTROL_MODIFIERS.filter { it.isModifier }

        val ALL_KEYS: List<WebKeyInjector.KeySpec> =
            GROUP_CONTROL_MODIFIERS + GROUP_ARROWS + GROUP_NAVIGATION + GROUP_SYMBOLS
    }

    private data class StyledChip(
        val view: TextView,
        val tone: ChipTone,
        val keySpec: WebKeyInjector.KeySpec? = null
    )

    private val modifierViews = mutableMapOf<String, TextView>()
    private val styledChips = mutableListOf<StyledChip>()
    private val dividerViews = mutableListOf<View>()
    private val repeatHandler = Handler(Looper.getMainLooper())
    internal val primaryDockRow: LinearLayout
    internal val groupedStripRow: LinearLayout
    internal val keyScroller: HorizontalScrollView
    internal val collapseButton: TextView
    internal val restoreButton: TextView
    private val collapsedStrip: LinearLayout
    private var lastModifierState: WebKeyInjector.ModifierState = WebKeyInjector.ModifierState()
    internal var isDarkTheme: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        private set

    var isCollapsedByUser: Boolean = false
        private set

    private val palette: Palette
        get() = if (isDarkTheme) DARK_PALETTE else LIGHT_PALETTE

    init {
        orientation = VERTICAL
        tag = "touch_accessory_bar"
        contentDescription = "Touch keyboard accessory bar"
        setBackgroundColor(palette.background)
        visibility = View.GONE

        groupedStripRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "touch_accessory_strip"
        }

        val groups = listOf(
            GROUP_CONTROL_MODIFIERS,
            GROUP_ARROWS,
            GROUP_NAVIGATION,
            GROUP_SYMBOLS
        )
        for ((groupIndex, group) in groups.withIndex()) {
            if (groupIndex > 0) {
                groupedStripRow.addView(createGroupSeparator())
            }
            for ((itemIndex, spec) in group.withIndex()) {
                val tone = if (spec.isModifier) ChipTone.MODIFIER else ChipTone.NEUTRAL
                val btn = createKeyView(spec, tone)
                if (spec.isModifier) {
                    modifierViews[spec.id] = btn
                }
                val lp = LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    if (itemIndex > 0) marginStart = dp(4)
                }
                groupedStripRow.addView(btn, lp)
            }
        }

        keyScroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(2), 0, dp(4), 0)
            addView(
                groupedStripRow,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        collapseButton = createActionButton(
            text = "▾",
            tagName = "key_collapse",
            description = "Hide accessory key bar",
            tone = ChipTone.CONTROL
        ) {
            setCollapsed(true)
        }

        primaryDockRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.surface)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            addView(keyScroller, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(createGroupSeparator())
            addView(collapseButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)))
        }

        restoreButton = createActionButton(
            text = "Keys ▴",
            tagName = "key_restore",
            description = "Show accessory key bar",
            tone = ChipTone.CONTROL
        ) {
            setCollapsed(false)
        }

        collapsedStrip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
            visibility = View.GONE
            addView(restoreButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)))
        }

        addView(createHorizontalHairline())
        addView(primaryDockRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(collapsedStrip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun applyTheme(darkTheme: Boolean) {
        if (isDarkTheme == darkTheme) return
        isDarkTheme = darkTheme
        val p = palette
        primaryDockRow.setBackgroundColor(p.surface)
        for (div in dividerViews) div.setBackgroundColor(p.outline)
        for (chip in styledChips) {
            val spec = chip.keySpec
            if (spec != null && spec.isModifier) {
                applyModifierChipVisual(chip.view, spec, lastModifierState.latchOf(spec.id))
            } else {
                applyKeyChipBackground(chip.view, chip.tone, WebKeyInjector.ModifierLatch.OFF)
            }
        }
        applyVisualState()
    }

    fun setInitialCollapsed(collapsed: Boolean) {
        isCollapsedByUser = collapsed
        applyVisualState()
    }

    fun setCollapsed(collapsed: Boolean) {
        if (isCollapsedByUser == collapsed) return
        isCollapsedByUser = collapsed
        applyVisualState()
        onCollapsedChanged(collapsed)
    }

    private fun applyVisualState() {
        if (isCollapsedByUser) {
            primaryDockRow.visibility = View.GONE
            collapsedStrip.visibility = View.VISIBLE
            setBackgroundColor(Color.TRANSPARENT)
        } else {
            primaryDockRow.visibility = View.VISIBLE
            collapsedStrip.visibility = View.GONE
            setBackgroundColor(palette.background)
        }
    }

    fun updateModifierHighlight(state: WebKeyInjector.ModifierState) {
        lastModifierState = state
        for (spec in MODIFIER_KEYS) {
            applyModifierChipVisual(modifierViews[spec.id], spec, state.latchOf(spec.id))
        }
    }

    private fun applyModifierChipVisual(
        view: TextView?,
        spec: WebKeyInjector.KeySpec,
        latch: WebKeyInjector.ModifierLatch
    ) {
        view ?: return
        view.text = when (latch) {
            WebKeyInjector.ModifierLatch.OFF -> spec.label
            WebKeyInjector.ModifierLatch.ARMED -> "${spec.label}·"
            WebKeyInjector.ModifierLatch.LOCKED -> "${spec.label}•"
        }
        view.contentDescription = when (latch) {
            WebKeyInjector.ModifierLatch.OFF -> spec.contentDescription
            WebKeyInjector.ModifierLatch.ARMED -> "${spec.contentDescription} armed"
            WebKeyInjector.ModifierLatch.LOCKED -> "${spec.contentDescription} locked"
        }
        applyKeyChipBackground(view, ChipTone.MODIFIER, latch)
    }

    /**
     * Shows the bar only when the soft keyboard (IME) is visible, an editable input or terminal
     * inside the workbench holds focus, no physical hardware keyboard is attached, and remaining
     * viewport height stays >= [MIN_CONTENT_HEIGHT_WITH_BAR_DP] (160dp).
     */
    fun updateVisibility(
        imeVisible: Boolean,
        editableFocused: Boolean,
        hardwareKeyboardAttached: Boolean,
        availableContentHeightPx: Int
    ) {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val availableDp = availableContentHeightPx / density
        val shouldShow = imeVisible &&
            editableFocused &&
            !hardwareKeyboardAttached &&
            availableDp >= MIN_CONTENT_HEIGHT_WITH_BAR_DP
        val targetVis = if (shouldShow) View.VISIBLE else View.GONE
        if (visibility != targetVis) {
            visibility = targetVis
        }
        applyVisualState()
    }

    private fun createHorizontalHairline(): View {
        return View(context).apply {
            setBackgroundColor(palette.outline)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        }.also { dividerViews.add(it) }
    }

    private fun createGroupSeparator(): View {
        return View(context).apply {
            tag = "key_group_separator"
            setBackgroundColor(palette.outline)
            layoutParams = LayoutParams(dp(1).coerceAtLeast(1), dp(28)).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            }
        }.also { dividerViews.add(it) }
    }

    private fun createKeyView(spec: WebKeyInjector.KeySpec, tone: ChipTone): TextView {
        val btn = createActionButton(
            text = spec.label,
            tagName = "key_${spec.id}",
            description = spec.contentDescription,
            tone = tone,
            spec = spec
        ) {
            onKeyClick(spec)
        }
        if (spec.id in REPEATABLE_KEY_IDS) {
            attachKeyRepeatTouchListener(btn, spec)
        }
        return btn
    }

    private fun attachKeyRepeatTouchListener(view: TextView, spec: WebKeyInjector.KeySpec) {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var repeatFired = false
        val repeatRunnable = object : Runnable {
            override fun run() {
                if (!view.isAttachedToWindow) return
                repeatFired = true
                onKeyClick(spec)
                repeatHandler.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    repeatFired = false
                    downX = event.x
                    downY = event.y
                    repeatHandler.removeCallbacks(repeatRunnable)
                    repeatHandler.postDelayed(repeatRunnable, REPEAT_INITIAL_DELAY_MS)
                    v.isPressed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.x - downX) > touchSlop ||
                        kotlin.math.abs(event.y - downY) > touchSlop ||
                        event.x < 0f || event.x > v.width ||
                        event.y < 0f || event.y > v.height
                    ) {
                        repeatHandler.removeCallbacks(repeatRunnable)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    repeatHandler.removeCallbacks(repeatRunnable)
                    v.isPressed = false
                    if (!repeatFired &&
                        event.x >= -touchSlop && event.x <= v.width + touchSlop &&
                        event.y >= -touchSlop && event.y <= v.height + touchSlop
                    ) {
                        v.performClick()
                    }
                    repeatFired = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    repeatHandler.removeCallbacks(repeatRunnable)
                    v.isPressed = false
                    repeatFired = false
                    true
                }
                else -> false
            }
        }
    }

    override fun onDetachedFromWindow() {
        repeatHandler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    private fun createActionButton(
        text: String,
        tagName: String,
        description: String,
        tone: ChipTone,
        spec: WebKeyInjector.KeySpec? = null,
        onTap: () -> Unit
    ): TextView {
        return TextView(context).apply {
            this.text = text
            this.tag = tagName
            this.contentDescription = description
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = if (spec != null && spec in GROUP_SYMBOLS) Typeface.MONOSPACE else Typeface.DEFAULT
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            isFocusable = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(48)
            )
            styledChips.add(StyledChip(this, tone, spec))
            applyKeyChipBackground(this, tone, WebKeyInjector.ModifierLatch.OFF)
            setOnClickListener { onTap() }
        }
    }

    private fun applyKeyChipBackground(
        view: TextView?,
        tone: ChipTone,
        latch: WebKeyInjector.ModifierLatch
    ) {
        view ?: return
        val p = palette
        val bg = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            when (latch) {
                WebKeyInjector.ModifierLatch.LOCKED -> {
                    setColor(p.accent)
                    setStroke(dp(1), p.accent)
                }
                WebKeyInjector.ModifierLatch.ARMED -> {
                    setColor(p.tonal)
                    setStroke(dp(1), p.accent)
                }
                WebKeyInjector.ModifierLatch.OFF -> {
                    setColor(p.field)
                    setStroke(dp(1), p.outline)
                }
            }
        }
        val textColor = when (latch) {
            WebKeyInjector.ModifierLatch.LOCKED -> p.onAccent
            WebKeyInjector.ModifierLatch.ARMED -> p.accent
            WebKeyInjector.ModifierLatch.OFF -> when (tone) {
                ChipTone.CONTROL -> p.secondary
                ChipTone.MODIFIER, ChipTone.NEUTRAL -> p.text
            }
        }
        view.setTextColor(textColor)
        view.background = bg
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}
