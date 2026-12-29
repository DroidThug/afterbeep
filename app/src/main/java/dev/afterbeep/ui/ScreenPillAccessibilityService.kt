package dev.afterbeep.ui

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Minimal AccessibilityService used solely to provide a window context for
 * TYPE_ACCESSIBILITY_OVERLAY so the Stage 1 "Screen call" pill can float cleanly
 * over the ColorOS 17 lock-screen dialer.
 *
 * Zero event snooping, zero window-content scraping (canRetrieveWindowContent="false").
 */
class ScreenPillAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: ScreenPillAccessibilityService? = null
    }
}
