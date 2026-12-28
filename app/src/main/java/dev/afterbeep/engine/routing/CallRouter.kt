package dev.afterbeep.engine.routing

import org.json.JSONObject

enum class CallRouteAction {
    /** Auto-decline immediately (e.g., India TRAI 140- telemarketing). */
    AUTO_DECLINE,
    /** Let the phone ring normally without screening/voicemail (e.g., starred contacts). */
    RING_THROUGH,
    /** Screen / answer with a per-contact custom audio clip. */
    CUSTOM_CLIP,
    /** Screen / answer with default greeting (tagged if TRAI 1600 bank/service). */
    SCREEN_DEFAULT,
}

data class CallRouteDecision(
    val action: CallRouteAction,
    val reason: String,
    val customClipFile: String? = null,
    val isTrai1600Service: Boolean = false,
)

/**
 * Pure-JVM deterministic call router shared by the shell-uid Engine and the main Android app.
 * Handles India TRAI prefixes (140- spam vs 1600- transactional/bank), ring-through allowlist,
 * and per-contact custom audio clips.
 */
object CallRouter {

    @JvmStatic
    fun evaluate(cfg: JSONObject, rawNumber: String?): CallRouteDecision {
        val number = rawNumber?.trim().orEmpty()
        val digits = normalizeIndiaDigits(number)

        // 1. TRAI 140- telemarketing auto-decline (India DND commercial prefix)
        if (cfg.optBoolean("autoDeclineTrai140", true) && isTrai140Spam(digits)) {
            return CallRouteDecision(CallRouteAction.AUTO_DECLINE, "trai_140_spam")
        }

        // 2. Ring-through allowlist (e.g., starred / favourite contacts)
        if (isInList(cfg.optJSONArray("ringThrough"), number)) {
            return CallRouteDecision(CallRouteAction.RING_THROUGH, "ring_through")
        }

        // 3. Per-contact custom audio clip mapping: { "<10-digit-tail>": "clip_name.wav" }
        val tail = digitsTail(number)
        val clips = cfg.optJSONObject("contactClips")
        if (tail.isNotEmpty() && clips != null) {
            val clip = clips.optString(tail, "")
            if (clip.isNotEmpty()) {
                return CallRouteDecision(
                    action = CallRouteAction.CUSTOM_CLIP,
                    reason = "contact_clip",
                    customClipFile = clip,
                )
            }
        }

        // 4. TRAI 1600- transactional/banking/service calls (never auto-decline; tag for screening)
        val is1600 = isTrai1600Service(digits)
        return CallRouteDecision(
            action = CallRouteAction.SCREEN_DEFAULT,
            reason = if (is1600) "trai_1600_service" else "default",
            isTrai1600Service = is1600,
        )
    }

    @JvmStatic
    fun isTrai140Spam(digits: String): Boolean =
        digits.startsWith("140") && digits.length >= 10

    @JvmStatic
    fun isTrai1600Service(digits: String): Boolean =
        digits.startsWith("1600") && digits.length >= 10

    /** Strips non-digits and leading India country code (91) or trunk 0. */
    @JvmStatic
    fun normalizeIndiaDigits(raw: String): String {
        val d = raw.filter { it.isDigit() }
        return when {
            d.startsWith("91") && d.length > 10 -> d.substring(2)
            d.startsWith("0") && d.length > 10 -> d.substring(1)
            else -> d
        }
    }

    @JvmStatic
    fun digitsTail(raw: String): String {
        val d = raw.filter { it.isDigit() }
        return if (d.length > 10) d.substring(d.length - 10) else d
    }

    private fun isInList(arr: org.json.JSONArray?, number: String): Boolean {
        if (arr == null || number.isEmpty()) return false
        val target = digitsTail(number)
        if (target.isEmpty()) return false
        for (i in 0 until arr.length()) {
            if (digitsTail(arr.optString(i)) == target) return true
        }
        return false
    }
}
