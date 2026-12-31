package dev.afterbeep.ui

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import dev.afterbeep.screening.ScreeningCoordinator
import dev.afterbeep.screening.ScreeningPhase
import dev.afterbeep.screening.ScreeningUiState

/**
 * Sleek Stage 1 floating "Screen call" pill shown ONLY during RINGING_OFFER.
 *
 *  - Prefers TYPE_ACCESSIBILITY_OVERLAY via ScreenPillAccessibilityService (works on both
 *    locked and unlocked screens, including above ColorOS 17's secure keyguard dialer).
 *  - Falls back to TYPE_APPLICATION_OVERLAY when unlocked and overlay permission is granted.
 *  - Smart positioning:
 *      Locked:   BOTTOM | CENTER_HORIZONTAL, y = 28% screenH (above ColorOS Answer/Decline).
 *      Unlocked: TOP | CENTER_HORIZONTAL,    y = 20% screenH (below ColorOS heads-up banner).
 *
 * Tapping "Screen call" dismisses the pill, answers silently into screening, and launches the
 * full-screen Compose ScreeningActivity (Luma Veil).
 */
class ScreeningOverlay(
    private val context: Context,
    private val coord: ScreeningCoordinator,
) {
    private val km = context.getSystemService(KeyguardManager::class.java)

    private var activeWm: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var shownLocked: Boolean? = null
    private var shownType: Int = 0
    private var dismissedCallStartMs = -1L
    private var currentState: ScreeningUiState = ScreeningUiState()

    fun update(state: ScreeningUiState) {
        currentState = state
        if (!state.active) {
            dismissedCallStartMs = -1L
            removeWindow()
            return
        }
        val isLocked = km?.isKeyguardLocked == true
        val a11y = ScreenPillAccessibilityService.instance
        val windowType = when {
            a11y != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(context) && !isLocked -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> 0
        }
        val shouldShow =
            state.phase == ScreeningPhase.RINGING_OFFER &&
                windowType != 0 &&
                !(state.startedAtMs > 0L && state.startedAtMs == dismissedCallStartMs)

        if (!shouldShow) {
            removeWindow()
            return
        }

        if (rootView == null || shownLocked != isLocked || shownType != windowType) {
            removeWindow()
            val targetWm = (a11y ?: context).getSystemService(WindowManager::class.java)
            if (targetWm != null) {
                showPill(targetWm, windowType, isLocked)
            }
        }
    }

    fun destroy() {
        removeWindow()
    }

    private fun showPill(wm: WindowManager, windowType: Int, isLocked: Boolean) {
        val screenH = context.resources.displayMetrics.heightPixels

        // No FLAG_SECURE so screenshots/recordings work while testing; keep FLAG_NOT_FOCUSABLE
        // so hardware volume keys and Back always stay routed to the stock dialer.
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            if (isLocked) {
                // Full-screen ColorOS dialer has "Incoming call" at ~29% from top and the green
                // swipe-up arc at ~62% (phone button centered at ~71% / 29% from bottom).
                // Place the pill cleanly in the open middle gap around ~46% from bottom.
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = (screenH * 0.46f).toInt()
            } else {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (screenH * 0.22f).toInt()
            }
        }

        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(fill = COLOR_PILL_BG, stroke = COLOR_BORDER, radiusDp = 99)
            setPadding(dp(16), dp(8), dp(8), dp(8))
            elevation = dp(14).toFloat()
        }

        val dot = View(context).apply {
            background = pillDrawable(fill = COLOR_ORANGE, stroke = 0, radiusDp = 99)
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(10)
            }
        }

        val screenBtn = TextView(context).apply {
            text = "Screen call"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            setPadding(0, dp(4), dp(14), dp(4))
            setOnClickListener {
                removeWindow()
                coord.acceptManualScreening()
                runCatching {
                    context.startActivity(
                        Intent(context, ScreeningActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    )
                }
            }
        }

        val divider = View(context).apply {
            setBackgroundColor(COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(18)).apply {
                marginEnd = dp(4)
            }
        }

        val dismissBtn = TextView(context).apply {
            text = "×"
            contentDescription = "Dismiss"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            gravity = Gravity.CENTER
            setTextColor(COLOR_MUTED)
            background = pillDrawable(fill = Color.TRANSPARENT, stroke = 0, radiusDp = 99)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener {
                dismissedCallStartMs = currentState.startedAtMs
                removeWindow()
            }
        }

        pill.addView(dot)
        pill.addView(screenBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        pill.addView(divider)
        pill.addView(dismissBtn)

        val added = runCatching {
            wm.addView(pill, lp)
            true
        }.onFailure {
            Log.w(TAG, "addView failed (type=$windowType locked=$isLocked): ${it.message}")
        }.getOrDefault(false)
        if (!added) return

        activeWm = wm
        rootView = pill
        shownLocked = isLocked
        shownType = windowType
    }

    private fun removeWindow() {
        val v = rootView
        val wm = activeWm
        rootView = null
        activeWm = null
        shownLocked = null
        shownType = 0
        if (v != null && wm != null) {
            runCatching { wm.removeViewImmediate(v) }
        }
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
        private val COLOR_PILL_BG = Color.argb(242, 22, 24, 30)
        private val COLOR_BORDER = Color.argb(72, 255, 255, 255)
        private val COLOR_DIVIDER = Color.argb(56, 255, 255, 255)
        private val COLOR_TEXT = Color.parseColor("#F3F4F7")
        private val COLOR_ORANGE = Color.parseColor("#FF6B4A")
        private val COLOR_MUTED = Color.parseColor("#B5BAC7")
    }
}
