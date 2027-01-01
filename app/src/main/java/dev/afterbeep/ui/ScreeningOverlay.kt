package dev.afterbeep.ui

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import dev.afterbeep.screening.ScreeningCoordinator
import dev.afterbeep.screening.ScreeningPhase
import dev.afterbeep.screening.ScreeningUiState

/**
 * Floating Triage "Screen call" pill shown ONLY during RINGING_OFFER.
 *
 *  - Prefers TYPE_ACCESSIBILITY_OVERLAY via ScreenPillAccessibilityService (works on both
 *    locked and unlocked screens, including above ColorOS 17's secure keyguard dialer).
 *  - Falls back to TYPE_APPLICATION_OVERLAY when unlocked and overlay permission is granted.
 *  - Smart positioning:
 *      Locked:   BOTTOM | CENTER_HORIZONTAL, y = 46% screenH (open gap above ColorOS Answer/Decline).
 *      Unlocked: TOP | CENTER_HORIZONTAL,    y = 22% screenH (below ColorOS heads-up banner).
 *
 * Styled to match Triage's Luma Veil obsidian-glass aesthetic with the Mint Triage Prism mark.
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
            setPadding(dp(14), dp(8), dp(8), dp(8))
            elevation = dp(18).toFloat()
            alpha = 0f
            scaleX = 0.94f
            scaleY = 0.94f
        }

        val prism = PrismMarkView(context, COLOR_MINT).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                marginEnd = dp(9)
            }
        }

        val screenBtn = TextView(context).apply {
            text = "Screen call"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.01f
            setTextColor(COLOR_TEXT)
            background = ripplePill(radiusDp = 99)
            setPadding(dp(2), dp(5), dp(14), dp(5))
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
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(16)).apply {
                marginEnd = dp(4)
            }
        }

        val dismissBtn = CloseGlyphView(context, COLOR_MUTED).apply {
            contentDescription = "Dismiss"
            background = ripplePill(radiusDp = 99)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener {
                dismissedCallStartMs = currentState.startedAtMs
                removeWindow()
            }
        }

        pill.addView(prism)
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

        pill.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()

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
            v.animate().cancel()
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

    private fun ripplePill(radiusDp: Int): RippleDrawable {
        val mask = pillDrawable(fill = Color.WHITE, stroke = 0, radiusDp = radiusDp)
        return RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE), null, mask)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    /** Crisp geometric Triage Prism mark (diamond outline with inner facet line). */
    private class PrismMarkView(context: Context, color: Int) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.color = color
            strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1.5f, resources.displayMetrics)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = Color.argb(46, Color.red(color), Color.green(color), Color.blue(color))
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val inset = strokePaint.strokeWidth
            val cx = w / 2f
            val cy = h / 2f
            path.reset()
            path.moveTo(cx, inset)
            path.lineTo(w - inset, cy)
            path.lineTo(cx, h - inset)
            path.lineTo(inset, cy)
            path.close()
            canvas.drawPath(path, fillPaint)
            canvas.drawPath(path, strokePaint)
            canvas.drawLine(cx, inset, cx, h - inset, strokePaint)
        }
    }

    /** Clean vector × glyph centered inside a 30dp touch target. */
    private class CloseGlyphView(context: Context, color: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.color = color
            strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1.6f, resources.displayMetrics)
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4.5f, resources.displayMetrics)
            canvas.drawLine(cx - r, cy - r, cx + r, cy + r, paint)
            canvas.drawLine(cx + r, cy - r, cx - r, cy + r, paint)
        }
    }

    companion object {
        private const val TAG = "ScreeningOverlay"
        private val COLOR_PILL_BG = Color.argb(238, 16, 18, 23)     // Obsidian glass (#101217)
        private val COLOR_BORDER = Color.argb(36, 255, 255, 255)    // Subtle hairline (~14%)
        private val COLOR_DIVIDER = Color.argb(28, 255, 255, 255)   // Subtle inner hairline
        private val COLOR_RIPPLE = Color.argb(38, 255, 255, 255)
        private val COLOR_TEXT = Color.parseColor("#F3F4F7")
        private val COLOR_MINT = Color.parseColor("#36D399")
        private val COLOR_MUTED = Color.parseColor("#9DA3B3")
    }
}
