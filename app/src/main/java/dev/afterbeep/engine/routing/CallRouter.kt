package dev.afterbeep.engine.routing

import org.json.JSONArray
import org.json.JSONObject

enum class CallRouteAction {
    /** Auto-decline immediately (e.g., India TRAI 140- telemarketing when enabled). */
    AUTO_DECLINE,
    /** Let the phone ring normally without screening/voicemail (e.g., starred contacts). */
    RING_THROUGH,
    /** Hand off to the Stage 1 duplex bridge for live screening. */
    LIVE_SCREEN,
    /** Answer via offline voicemail with a per-contact custom audio clip. */
    CUSTOM_CLIP,
    /** Answer via offline voicemail with default greeting. */
    VOICEMAIL_DEFAULT,
}

data class CallRouteDecision(
    val action: CallRouteAction,
    val reason: String,
    val customClipFile: String? = null,
    val isKnownContact: Boolean = false,
    val isTrai1600Service: Boolean = false,
)

/**
 * Pure-JVM deterministic call router shared by the shell-uid Engine and the main Android app.
 *
 * All TRAI and live-screening rules are strictly opt-in (default false) so behavior matches
 * stock Afterbeep out of the box.
 */
object CallRouter {

    @JvmStatic
    fun evaluate(cfg: JSONObject, rawNumber: String?): CallRouteDecision {
        val number = rawNumber?.trim().orEmpty()
        val digits = normalizeIndiaDigits(number)
        val tail = digitsTail(number)
        val isKnown = isInList(cfg.optJSONArray("knownNumbers"), tail)
        val is1600 = cfg.optBoolean("tagTrai1600", false) && isTrai1600Service(digits)

        // 1. Ring-through allowlist (starred contacts + 1-tap Allowed numbers)
        // Checked before AUTO_DECLINE so explicitly allowing a blocked number always lets it ring through.
        if (isInList(cfg.optJSONArray("ringThrough"), tail)) {
            return CallRouteDecision(CallRouteAction.RING_THROUGH, "ring_through", isKnownContact = isKnown)
        }

        // 2. Optional TRAI 140- telemarketing auto-decline (OFF by default)
        if (cfg.optBoolean("autoDeclineTrai140", false) && isTrai140Spam(digits)) {
            return CallRouteDecision(CallRouteAction.AUTO_DECLINE, "trai_140_spam", isKnownContact = isKnown)
        }

        // 3. Explicit per-contact live-screen list (works for specific saved contacts)
        if (isInList(cfg.optJSONArray("liveScreenContacts"), tail)) {
            return CallRouteDecision(
                action = CallRouteAction.LIVE_SCREEN,
                reason = "known_screen_list",
                isKnownContact = isKnown,
                isTrai1600Service = is1600,
            )
        }

        // Check optional per-contact custom clip (under clips/) — used by either live screening or voicemail
        val clips = cfg.optJSONObject("contactClips")
        val customClip = if (tail.isNotEmpty() && clips != null) {
            clips.optString(tail, "").takeIf { it.isNotEmpty() }
        } else null

        // 4. Caller-group live screening defaults (both OFF by default)
        // Checked BEFORE offline CUSTOM_CLIP so live-screened contacts still get live screening with their clip.
        val liveScreenUnknown = cfg.optBoolean("liveScreenUnknown", false)
        val liveScreenKnown = cfg.optBoolean("liveScreenKnown", false)
        if ((!isKnown && liveScreenUnknown) || (isKnown && liveScreenKnown)) {
            return CallRouteDecision(
                action = CallRouteAction.LIVE_SCREEN,
                reason = when {
                    is1600 -> "trai_1600_service"
                    isKnown -> "live_screen_known"
                    else -> "live_screen_unknown"
                },
                customClipFile = customClip,
                isKnownContact = isKnown,
                isTrai1600Service = is1600,
            )
        }

        // 5. Per-contact custom audio clip override (offline voicemail when not live-screened)
        if (customClip != null) {
            return CallRouteDecision(
                action = CallRouteAction.CUSTOM_CLIP,
                reason = "contact_clip",
                customClipFile = customClip,
                isKnownContact = isKnown,
                isTrai1600Service = is1600,
            )
        }

        // 6. Per-group offline voicemail fallback after ringSeconds
        val wantVoicemail = if (isKnown) cfg.optBoolean("knownVoicemail", true) else cfg.optBoolean("unknownVoicemail", true)
        if (!wantVoicemail) {
            return CallRouteDecision(
                action = CallRouteAction.RING_THROUGH,
                reason = if (isKnown) "known_ring_normally" else "unknown_ring_normally",
                isKnownContact = isKnown,
                isTrai1600Service = is1600,
            )
        }
        return CallRouteDecision(
            action = CallRouteAction.VOICEMAIL_DEFAULT,
            reason = if (is1600) "trai_1600_service" else "default",
            isKnownContact = isKnown,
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

    private fun isInList(arr: JSONArray?, targetTail: String): Boolean {
        if (arr == null || targetTail.isEmpty()) return false
        for (i in 0 until arr.length()) {
            if (digitsTail(arr.optString(i)) == targetTail) return true
        }
        return false
    }
}
