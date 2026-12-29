package dev.afterbeep.ui

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import dev.afterbeep.screening.ScreeningCoordinator
import dev.afterbeep.screening.ScreeningPhase
import dev.afterbeep.screening.ScreeningUiState

/**
 * Lightweight Stage 1 floating offer card shown ONLY during RINGING_OFFER while the phone
 * is unlocked (since Android 12+ / ColorOS 17 blocks third-party TYPE_APPLICATION_OVERLAY
 * windows over secure keyguard).
 *
 * Tapping "Screen call" immediately dismisses the overlay, answers silently into screening,
 * and opens the full-screen Compose ScreeningActivity (Luma Veil).
 */
class ScreeningOverlay(
    private val context: Context,
    private val coord: ScreeningCoordinator,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val km = context.getSystemService(KeyguardManager::class.java)

    private var rootView: LinearLayout? = null
    private var offerTitle: TextView? = null
    private var offerSubtitle: TextView? = null
    private var dismissedCallStartMs = -1L
    private var currentState: ScreeningUiState = ScreeningUiState()

    fun update(state: ScreeningUiState) {
        currentState = state
        if (!state.active) {
            dismissedCallStartMs = -1L
            removeWindow()
            return
        }
        val shouldShow =
            state.phase == ScreeningPhase.RINGING_OFFER &&
                Settings.canDrawOverlays(context) &&
                km?.isKeyguardLocked != true &&
                !(state.startedAtMs > 0L && state.startedAtMs == dismissedCallStartMs)

        if (!shouldShow) {
            removeWindow()
            return
        }

        if (rootView == null) {
            showOfferCard(state)
        } else {
            bindOffer(state)
        }
    }

    fun destroy() {
        removeWindow()
    }

    private fun showOfferCard(state: ScreeningUiState) {
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels
        val cardW = (screenW - dp(32)).coerceAtMost(dp(420))

        // No FLAG_SECURE so screenshots/recordings work while testing; keep FLAG_NOT_FOCUSABLE
        // so hardware volume keys and Back always stay routed to the stock dialer.
        val lp = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (screenH * 0.34f).toInt()
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(fill = COLOR_CARD_BG, stroke = COLOR_BORDER_WARM, radiusDp = 24)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(COLOR_MUTED)
            setPadding(0, 0, 0, dp(14))
        }
        offerSubtitle = sub
        card.addView(sub)

        val screenBtn = makeButton(
            label = "Screen call",
            bgColor = COLOR_ORANGE,
            textColor = COLOR_INK,
            strokeColor = COLOR_ORANGE,
            heightDp = 48,
        ) {
            removeWindow()
            coord.acceptManualScreening()
            runCatching {
                context.startActivity(
                    Intent(context, ScreeningActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }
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
        val dismissBtn = makeButton(
            label = "Dismiss",
            bgColor = COLOR_GLASS_BTN,
            textColor = COLOR_TEXT,
            strokeColor = COLOR_BORDER,
            heightDp = 42,
        ) {
            dismissedCallStartMs = currentState.startedAtMs
            removeWindow()
        }
        val hangupBtn = makeButton(
            label = "Hang Up",
            bgColor = COLOR_RED,
            textColor = COLOR_WHITE,
            strokeColor = COLOR_RED,
            heightDp = 42,
        ) {
            removeWindow()
            coord.hangup()
        }
        row.addView(dismissBtn, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        row.addView(hangupBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        card.addView(row)

        val added = runCatching {
            wm.addView(card, lp)
            true
        }.onFailure {
            Log.w(TAG, "addView failed: ${it.message}")
        }.getOrDefault(false)
        if (!added) return

        rootView = card
        bindOffer(state)
    }

    private fun bindOffer(state: ScreeningUiState) {
        offerTitle?.text = state.displayName
        offerSubtitle?.text = buildString {
            append("Incoming call")
            if (state.isTrai1600) append(" · TRAI 1600 Bank/Service")
        }
    }

    private fun removeWindow() {
        val v = rootView
        rootView = null
        offerTitle = null
        offerSubtitle = null
        if (v != null) {
            runCatching { wm.removeViewImmediate(v) }
        }
    }

    private fun makeButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        strokeColor: Int,
        heightDp: Int,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(textColor)
        background = pillDrawable(fill = bgColor, stroke = strokeColor, radiusDp = 99)
        minHeight = dp(heightDp)
        setOnClickListener { onClick() }
    }

    private fun pillDrawable(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    companion object {
        private const val TAG = "ScreeningOverlay"
        private val COLOR_INK = Color.parseColor("#0B0C10")
        private val COLOR_CARD_BG = Color.argb(232, 18, 20, 26)
        private val COLOR_GLASS_BTN = Color.argb(46, 255, 255, 255)
        private val COLOR_BORDER = Color.argb(48, 255, 255, 255)
        private val COLOR_BORDER_WARM = Color.argb(90, 255, 138, 76)
        private val COLOR_TEXT = Color.parseColor("#F3F4F7")
        private val COLOR_MUTED = Color.parseColor("#9AA1B0")
        private val COLOR_ORANGE = Color.parseColor("#FF8A4C")
        private val COLOR_RED = Color.parseColor("#FF5470")
        private val COLOR_WHITE = Color.WHITE
    }
}
