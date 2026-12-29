package dev.afterbeep.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.afterbeep.screening.QuickReplyChip
import dev.afterbeep.screening.ScreeningCoordinator
import dev.afterbeep.screening.ScreeningPhase
import dev.afterbeep.screening.ScreeningUiState
import dev.afterbeep.screening.TranscriptLine
import kotlin.math.abs

/**
 * Two-stage WindowManager overlay driven directly by ScreeningService + ScreeningCoordinator.state.
 * Eliminates the ColorOS lock-screen Activity focus race against InCallActivity.
 *
 *  - Stage 1 (RINGING_OFFER): compact dark-glass card ~34% from top with Screen call / Dismiss / Hang Up.
 *  - Stage 2 (active screening): draggable, collapsible card with side pill capsule, sticky-bottom
 *    transcript scroll (atBottom 28dp), quick-reply chips, custom-reply EditText with smart
 *    FLAG_NOT_FOCUSABLE handoff, and Answer Live / Listen In / Hang Up controls.
 */
class ScreeningOverlay(
    private val context: Context,
    private val coord: ScreeningCoordinator,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val imm = context.getSystemService(InputMethodManager::class.java)
    private val prefs = context.getSharedPreferences("screening_overlay", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootContainer: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var stage: OverlayStage = OverlayStage.NONE
    private var collapsed = false
    private var dismissedCallStartMs = -1L
    private var inputFocused = false
    private var imeWasVisible = false
    private var savedYOffsetPx: Int = prefs.getInt(KEY_Y_OFFSET, -1)

    // Stage 1 refs
    private var offerTitle: TextView? = null
    private var offerSubtitle: TextView? = null

    // Stage 2 refs
    private var activeTitle: TextView? = null
    private var activeSubtitle: TextView? = null
    private var transcriptScroll: ScrollView? = null
    private var transcriptList: LinearLayout? = null
    private var replyInput: EditText? = null
    private var listenBtn: TextView? = null
    private var statusView: TextView? = null
    private var lastTranscriptKey: String = ""
    private var currentState: ScreeningUiState = ScreeningUiState()

    private enum class OverlayStage { NONE, OFFER, ACTIVE_CARD, ACTIVE_PILL }

    private val timerTick = object : Runnable {
        override fun run() {
            val s = currentState
            if (s.active && stage == OverlayStage.ACTIVE_CARD) {
                updateActiveSubtitle(s)
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    fun update(state: ScreeningUiState) {
        currentState = state
        if (!state.active || state.phase == ScreeningPhase.IDLE || !Settings.canDrawOverlays(context)) {
            if (!state.active) {
                dismissedCallStartMs = -1L
                collapsed = false
            }
            removeWindow()
            return
        }
        if (state.startedAtMs > 0L && state.startedAtMs == dismissedCallStartMs) {
            removeWindow()
            return
        }

        val targetStage = when {
            state.phase == ScreeningPhase.RINGING_OFFER -> OverlayStage.OFFER
            collapsed -> OverlayStage.ACTIVE_PILL
            else -> OverlayStage.ACTIVE_CARD
        }

        if (targetStage != stage) {
            releaseInputFocus()
            showStage(targetStage, state)
        } else {
            bindState(targetStage, state)
        }
    }

    fun destroy() {
        mainHandler.removeCallbacks(timerTick)
        releaseInputFocus()
        removeWindow()
    }

    private fun baseFlags(focusable: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_SECURE
        if (!focusable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        } else {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        return flags
    }

    private fun defaultYForStage(target: OverlayStage): Int {
        val screenH = context.resources.displayMetrics.heightPixels
        return when (target) {
            OverlayStage.OFFER -> (screenH * 0.34f).toInt()
            OverlayStage.ACTIVE_CARD -> {
                if (savedYOffsetPx >= dp(64)) savedYOffsetPx.coerceAtMost((screenH * 0.65f).toInt())
                else (screenH * 0.14f).toInt()
            }
            OverlayStage.ACTIVE_PILL -> {
                if (savedYOffsetPx >= dp(64)) savedYOffsetPx.coerceAtMost((screenH * 0.80f).toInt())
                else (screenH * 0.24f).toInt()
            }
            OverlayStage.NONE -> 0
        }
    }

    private fun showStage(target: OverlayStage, state: ScreeningUiState) {
        removeWindow()
        stage = target
        inputFocused = false
        imeWasVisible = false
        lastTranscriptKey = ""

        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (inputFocused && event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    releaseInputFocus()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (inputFocused && event.action == MotionEvent.ACTION_OUTSIDE) {
                    releaseInputFocus()
                    return true
                }
                return super.onTouchEvent(event)
            }
        }

        root.setOnApplyWindowInsetsListener { _, insets ->
            val imeVisible = insets.isVisible(WindowInsets.Type.ime())
            if (imeWasVisible && !imeVisible && inputFocused) {
                releaseInputFocus()
            }
            imeWasVisible = imeVisible
            insets
        }

        val screenW = context.resources.displayMetrics.widthPixels
        val lp = when (target) {
            OverlayStage.OFFER -> {
                val cardW = (screenW - dp(32)).coerceAtMost(dp(420))
                WindowManager.LayoutParams(
                    cardW,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    baseFlags(focusable = false),
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = defaultYForStage(target)
                }
            }
            OverlayStage.ACTIVE_CARD -> {
                val cardW = (screenW - dp(24)).coerceAtMost(dp(440))
                WindowManager.LayoutParams(
                    cardW,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    baseFlags(focusable = false),
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = defaultYForStage(target)
                    softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                }
            }
            OverlayStage.ACTIVE_PILL -> {
                WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    baseFlags(focusable = false),
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = dp(8)
                    y = defaultYForStage(target)
                }
            }
            OverlayStage.NONE -> return
        }

        val content = when (target) {
            OverlayStage.OFFER -> buildOfferCard(state)
            OverlayStage.ACTIVE_CARD -> buildActiveCard(state)
            OverlayStage.ACTIVE_PILL -> buildCollapsedPill()
            OverlayStage.NONE -> return
        }
        root.addView(
            content,
            FrameLayout.LayoutParams(
                if (target == OverlayStage.ACTIVE_PILL) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val added = runCatching {
            wm.addView(root, lp)
            true
        }.onFailure {
            Log.w(TAG, "addView failed (stage=$target): ${it.message}")
        }.getOrDefault(false)
        if (!added) {
            stage = OverlayStage.NONE
            return
        }

        rootContainer = root
        params = lp
        bindState(target, state)

        mainHandler.removeCallbacks(timerTick)
        if (target == OverlayStage.ACTIVE_CARD) {
            mainHandler.postDelayed(timerTick, 1000L)
        }
    }

    private fun removeWindow() {
        mainHandler.removeCallbacks(timerTick)
        val view = rootContainer
        rootContainer = null
        params = null
        stage = OverlayStage.NONE
        offerTitle = null
        offerSubtitle = null
        activeTitle = null
        activeSubtitle = null
        transcriptScroll = null
        transcriptList = null
        replyInput = null
        listenBtn = null
        statusView = null
        inputFocused = false
        imeWasVisible = false
        if (view != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private fun acquireInputFocus() {
        val root = rootContainer ?: return
        val lp = params ?: return
        val input = replyInput ?: return
        if (!inputFocused) {
            inputFocused = true
            lp.flags = baseFlags(focusable = true)
            runCatching { wm.updateViewLayout(root, lp) }
        }
        input.postDelayed({
            if (!inputFocused) return@postDelayed
            input.requestFocus()
            runCatching { imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
        }, 40L)
    }

    private fun releaseInputFocus() {
        val root = rootContainer
        val lp = params
        val input = replyInput
        if (input != null) {
            runCatching {
                imm?.hideSoftInputFromWindow(input.windowToken, 0)
                input.clearFocus()
            }
        }
        if (inputFocused && root != null && lp != null) {
            inputFocused = false
            lp.flags = baseFlags(focusable = false)
            runCatching { wm.updateViewLayout(root, lp) }
        } else {
            inputFocused = false
        }
    }

    private fun bindState(target: OverlayStage, state: ScreeningUiState) {
        when (target) {
            OverlayStage.OFFER -> {
                offerTitle?.text = state.displayName
                offerSubtitle?.text = buildString {
                    append("Incoming call")
                    if (state.isTrai1600) append(" · TRAI 1600 Bank/Service")
                }
            }
            OverlayStage.ACTIVE_CARD -> {
                activeTitle?.text = state.displayName
                updateActiveSubtitle(state)
                statusView?.text = when {
                    state.phase == ScreeningPhase.ANSWERING -> "Answering silently…"
                    state.phase == ScreeningPhase.GREETING -> "Playing screening opener…"
                    state.phase == ScreeningPhase.SPEAKING -> "Speaking reply…"
                    state.earPeekEnabled -> "Listening in (mic muted)"
                    else -> "Listening…"
                }
                listenBtn?.apply {
                    text = if (state.earPeekEnabled) "Listening" else "Listen In"
                    background = pillDrawable(
                        fill = if (state.earPeekEnabled) COLOR_WHITE else COLOR_GLASS_BTN,
                        stroke = COLOR_BORDER,
                        radiusDp = 99f,
                    )
                    setTextColor(if (state.earPeekEnabled) COLOR_INK else COLOR_TEXT)
                }
                updateTranscript(state.transcript, state.partialText)
            }
            OverlayStage.ACTIVE_PILL, OverlayStage.NONE -> Unit
        }
    }

    private fun updateActiveSubtitle(state: ScreeningUiState) {
        val elapsedSec = if (state.startedAtMs > 0L) {
            ((System.currentTimeMillis() - state.startedAtMs) / 1000L).toInt().coerceAtLeast(0)
        } else 0
        val timer = "%02d:%02d".format(elapsedSec / 60, elapsedSec % 60)
        val prefix = if (state.isTrai1600) "TRAI 1600 · " else "Screening · "
        activeSubtitle?.text = prefix + timer
    }

    private fun updateTranscript(lines: List<TranscriptLine>, partial: String) {
        val list = transcriptList ?: return
        val scroll = transcriptScroll ?: return
        val key = "${lines.size}:${lines.lastOrNull()?.timestampMs}:${partial}"
        if (key == lastTranscriptKey) return
        val hadContent = lastTranscriptKey.isNotEmpty()
        val wasAtBottom = !hadContent || isAtBottom(scroll, dp(28))
        lastTranscriptKey = key

        list.removeAllViews()
        if (lines.isEmpty() && partial.isBlank()) {
            val placeholder = TextView(context).apply {
                text = "Waiting for caller to speak…"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(COLOR_MUTED)
                setPadding(dp(4), dp(8), dp(4), dp(8))
            }
            list.addView(placeholder)
        } else {
            lines.forEach { line -> list.addView(buildBubbleRow(line.fromCaller, line.text, isPartial = false)) }
            if (partial.isNotBlank()) {
                list.addView(buildBubbleRow(fromCaller = true, text = "$partial…", isPartial = true))
            }
        }

        if (wasAtBottom) {
            scroll.post {
                val child = scroll.getChildAt(0) ?: return@post
                scroll.scrollTo(0, (child.height - scroll.height).coerceAtLeast(0))
            }
        }
    }

    private fun isAtBottom(scroll: ScrollView, thresholdPx: Int): Boolean {
        val child = scroll.getChildAt(0) ?: return true
        val distance = child.bottom - (scroll.height + scroll.scrollY)
        return distance <= thresholdPx
    }

    private fun buildBubbleRow(fromCaller: Boolean, text: String, isPartial: Boolean): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (fromCaller) Gravity.START else Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        val bubble = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(2).toFloat(), 1f)
            maxWidth = dp(260)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setTextColor(
                when {
                    fromCaller && isPartial -> Color.argb(215, 243, 244, 247)
                    fromCaller -> COLOR_TEXT
                    else -> COLOR_AMBER
                }
            )
            background = pillDrawable(
                fill = if (fromCaller) COLOR_CALLER_BUBBLE else COLOR_SELF_BUBBLE,
                stroke = if (fromCaller) COLOR_BORDER else COLOR_BORDER_WARM,
                radiusDp = 16f,
            )
        }
        row.addView(bubble)
        return row
    }

    private fun buildOfferCard(state: ScreeningUiState): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(fill = COLOR_CARD_BG, stroke = COLOR_BORDER_WARM, radiusDp = 24f)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            elevation = dp(12).toFloat()
        }

        val tag = TextView(context).apply {
            text = "AFTERBEEP"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(COLOR_ORANGE)
        }
        card.addView(tag)

        val title = TextView(context).apply {
            text = state.displayName
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(2))
        }
        offerTitle = title
        card.addView(title)

        val sub = TextView(context).apply {
            text = "Incoming call"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(COLOR_MUTED)
            setPadding(0, 0, 0, dp(14))
        }
        offerSubtitle = sub
        card.addView(sub)

        val screenBtn = makeActionButton(
            label = "Screen call",
            bgColor = COLOR_ORANGE,
            textColor = COLOR_INK,
            strokeColor = COLOR_ORANGE,
            heightDp = 48,
        ) {
            coord.acceptManualScreening()
        }
        card.addView(
            screenBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(10)
            },
        )

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val dismissBtn = makeActionButton(
            label = "Dismiss",
            bgColor = COLOR_GLASS_BTN,
            textColor = COLOR_TEXT,
            strokeColor = COLOR_BORDER,
            heightDp = 42,
        ) {
            dismissedCallStartMs = currentState.startedAtMs
            removeWindow()
        }
        val hangupBtn = makeActionButton(
            label = "Hang Up",
            bgColor = COLOR_RED,
            textColor = COLOR_WHITE,
            strokeColor = COLOR_RED,
            heightDp = 42,
        ) {
            coord.hangup()
        }
        row.addView(
            dismissBtn,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) },
        )
        row.addView(
            hangupBtn,
            LinearLayout.LayoutParams(0, dp(42), 1f),
        )
        card.addView(row)
        return card
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildActiveCard(state: ScreeningUiState): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(fill = COLOR_CARD_BG, stroke = COLOR_BORDER_WARM, radiusDp = 24f)
            setPadding(dp(14), dp(8), dp(14), dp(14))
            elevation = dp(14).toFloat()
            setOnClickListener {
                if (inputFocused) releaseInputFocus()
            }
        }

        // Draggable header with pill handle, caller title, and collapse button
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(8))
        }
        val handle = View(context).apply {
            background = pillDrawable(fill = Color.argb(95, 255, 255, 255), stroke = 0, radiusDp = 99f)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            }
        }
        header.addView(handle)

        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(context).apply {
            text = state.displayName
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        activeTitle = title
        val sub = TextView(context).apply {
            text = "Screening · 00:00"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(COLOR_MUTED)
        }
        activeSubtitle = sub
        titleCol.addView(title)
        titleCol.addView(sub)

        val collapseBtn = TextView(context).apply {
            text = "Minimize"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            background = pillDrawable(fill = COLOR_GLASS_BTN, stroke = COLOR_BORDER, radiusDp = 99f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                collapsed = true
                releaseInputFocus()
                showStage(OverlayStage.ACTIVE_PILL, currentState)
            }
        }
        titleRow.addView(titleCol)
        titleRow.addView(collapseBtn)
        header.addView(titleRow)
        attachDragListener(header)
        card.addView(header)

        // Sticky-bottom transcript ScrollView
        val screenH = context.resources.displayMetrics.heightPixels
        val scrollMaxH = (screenH * 0.25f).toInt().coerceIn(dp(150), dp(240))
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            background = pillDrawable(fill = Color.argb(120, 11, 12, 16), stroke = COLOR_BORDER, radiusDp = 16f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                scrollMaxH,
            ).apply { bottomMargin = dp(8) }
        }
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        scroll.addView(list)
        transcriptScroll = scroll
        transcriptList = list
        card.addView(scroll)

        // Status line
        val status = TextView(context).apply {
            text = "Listening…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(COLOR_AMBER)
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        statusView = status
        card.addView(status)

        // Quick-reply chips horizontal row
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val chipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        coord.defaultChips.forEach { chip -> chipRow.addView(buildChipView(chip)) }
        chipScroll.addView(chipRow)
        card.addView(chipScroll)

        // Custom-reply EditText capsule with smart FLAG_NOT_FOCUSABLE handoff
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(fill = COLOR_GLASS_BTN, stroke = COLOR_BORDER, radiusDp = 99f)
            setPadding(dp(14), dp(4), dp(6), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46),
            ).apply { bottomMargin = dp(12) }
        }
        val edit = EditText(context).apply {
            hint = "Type to speak…"
            setHintTextColor(COLOR_MUTED)
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_UP) {
                    acquireInputFocus()
                }
                false
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    val txt = text.toString().trim()
                    if (txt.isNotEmpty()) {
                        coord.speakCustomText(txt)
                        setText("")
                    }
                    releaseInputFocus()
                    true
                } else {
                    false
                }
            }
        }
        replyInput = edit
        val sendBtn = TextView(context).apply {
            text = "↑"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(COLOR_INK)
            background = pillDrawable(fill = COLOR_WHITE, stroke = 0, radiusDp = 99f)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener {
                val txt = edit.text.toString().trim()
                if (txt.isNotEmpty()) {
                    coord.speakCustomText(txt)
                    edit.setText("")
                }
                releaseInputFocus()
            }
        }
        inputRow.addView(edit)
        inputRow.addView(sendBtn)
        card.addView(inputRow)

        // Controls row: Listen In | Hang Up | Answer Live
        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val peek = makeActionButton(
            label = if (state.earPeekEnabled) "Listening" else "Listen In",
            bgColor = if (state.earPeekEnabled) COLOR_WHITE else COLOR_GLASS_BTN,
            textColor = if (state.earPeekEnabled) COLOR_INK else COLOR_TEXT,
            strokeColor = COLOR_BORDER,
            heightDp = 44,
        ) {
            coord.toggleEarPeek()
        }
        listenBtn = peek
        val hangup = makeActionButton(
            label = "Hang Up",
            bgColor = COLOR_RED,
            textColor = COLOR_WHITE,
            strokeColor = COLOR_RED,
            heightDp = 44,
        ) {
            coord.hangup()
        }
        val answer = makeActionButton(
            label = "Answer Live",
            bgColor = COLOR_MINT,
            textColor = COLOR_INK,
            strokeColor = COLOR_MINT,
            heightDp = 44,
        ) {
            coord.answerLive()
        }
        controls.addView(peek, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        controls.addView(hangup, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        controls.addView(answer, LinearLayout.LayoutParams(0, dp(44), 1.15f))
        card.addView(controls)

        return card
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCollapsedPill(): View {
        val pill = TextView(context).apply {
            text = "Screening · Expand"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            background = pillDrawable(fill = COLOR_CARD_BG, stroke = COLOR_ORANGE, radiusDp = 99f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            elevation = dp(12).toFloat()
        }
        var downRawY = 0f
        var startY = 0
        var dragged = false
        pill.setOnTouchListener { _, ev ->
            val lp = params ?: return@setOnTouchListener false
            val root = rootContainer ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = ev.rawY
                    startY = lp.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (ev.rawY - downRawY).toInt()
                    if (abs(dy) > dp(6)) dragged = true
                    val maxY = (context.resources.displayMetrics.heightPixels * 0.85f).toInt()
                    lp.y = (startY + dy).coerceIn(dp(64), maxY)
                    runCatching { wm.updateViewLayout(root, lp) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragged) {
                        savedYOffsetPx = lp.y
                        prefs.edit().putInt(KEY_Y_OFFSET, savedYOffsetPx).apply()
                    } else {
                        collapsed = false
                        showStage(OverlayStage.ACTIVE_CARD, currentState)
                    }
                    true
                }
                else -> false
            }
        }
        return pill
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(handle: View) {
        var downRawY = 0f
        var startY = 0
        handle.setOnTouchListener { _, ev ->
            val lp = params ?: return@setOnTouchListener false
            val root = rootContainer ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = ev.rawY
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxY = (context.resources.displayMetrics.heightPixels * 0.72f).toInt()
                    lp.y = (startY + (ev.rawY - downRawY).toInt()).coerceIn(dp(56), maxY)
                    runCatching { wm.updateViewLayout(root, lp) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    savedYOffsetPx = lp.y
                    prefs.edit().putInt(KEY_Y_OFFSET, savedYOffsetPx).apply()
                    true
                }
                else -> false
            }
        }
    }

    private fun buildChipView(chip: QuickReplyChip): View = TextView(context).apply {
        text = chip.label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        setTextColor(COLOR_TEXT)
        background = pillDrawable(fill = COLOR_GLASS_BTN, stroke = COLOR_BORDER, radiusDp = 99f)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(8) }
        setOnClickListener { coord.sendQuickReply(chip) }
    }

    private fun makeActionButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        strokeColor: Int,
        heightDp: Int,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(textColor)
        background = pillDrawable(fill = bgColor, stroke = strokeColor, radiusDp = 99f)
        minHeight = dp(heightDp)
        setOnClickListener { onClick() }
    }

    private fun pillDrawable(fill: Int, stroke: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    companion object {
        private const val TAG = "ScreeningOverlay"
        private const val KEY_Y_OFFSET = "y_offset_px"

        private val COLOR_INK = Color.parseColor("#0B0C10")
        private val COLOR_CARD_BG = Color.argb(232, 18, 20, 26)
        private val COLOR_GLASS_BTN = Color.argb(46, 255, 255, 255)
        private val COLOR_CALLER_BUBBLE = Color.argb(115, 0, 0, 0)
        private val COLOR_SELF_BUBBLE = Color.argb(38, 255, 255, 255)
        private val COLOR_BORDER = Color.argb(48, 255, 255, 255)
        private val COLOR_BORDER_WARM = Color.argb(90, 255, 138, 76)
        private val COLOR_TEXT = Color.parseColor("#F3F4F7")
        private val COLOR_MUTED = Color.parseColor("#9AA1B0")
        private val COLOR_AMBER = Color.parseColor("#FFB547")
        private val COLOR_ORANGE = Color.parseColor("#FF8A4C")
        private val COLOR_MINT = Color.parseColor("#43E5A0")
        private val COLOR_RED = Color.parseColor("#FF5470")
        private val COLOR_WHITE = Color.WHITE
    }
}
