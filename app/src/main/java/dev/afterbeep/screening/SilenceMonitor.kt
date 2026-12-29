package dev.afterbeep.screening

import kotlin.math.sqrt

/**
 * Lightweight PCM-energy dead-air detector for live call screening.
 *
 * Driven directly by incoming 16 kHz mono PCM16 downlink frames (zero extra threads):
 *  - While LISTENING, if no caller speech is detected for [firstSilenceMs] (4.2 s),
 *    emits [Action.PROMPT_CALLER] once.
 *  - After the prompt finishes playing, if still silent for [hangupSilenceMs] (2.5 s),
 *    emits [Action.AUTO_HANGUP].
 *  - In passive live-voicemail mode, never interrupts the caller with a prompt; instead
 *    auto-hangs up only after the caller has spoken and then gone silent for [voicemailEndSilenceMs].
 *  - Call [pauseForTyping] whenever the user types in the reply box to hold off for 6 s.
 */
class SilenceMonitor(
    private val firstSilenceMs: Long = 4_200L,
    private val hangupSilenceMs: Long = 2_500L,
    private val voicemailEndSilenceMs: Long = 5_000L,
    private val speechRmsThreshold: Double = 700.0,
    private val minSpeechFrames: Int = 3,
) {
    enum class Action { NONE, PROMPT_CALLER, AUTO_HANGUP }

    private val lock = Any()
    private var lastVoiceAtMs = 0L
    private var pausedUntilMs = 0L
    private var promptSent = false
    private var hangupSent = false
    private var sawCallerSpeech = false
    private var consecutiveSpeechFrames = 0
    private var armed = false

    /** Start or re-arm the silence clock (e.g., right after the assistant finishes speaking). */
    fun arm(nowMs: Long = System.currentTimeMillis(), afterPrompt: Boolean = false) {
        synchronized(lock) {
            armed = true
            lastVoiceAtMs = nowMs
            if (afterPrompt) {
                promptSent = true
            }
        }
    }

    /** Temporarily pause counting while the assistant is speaking or TTS is draining. */
    fun disarm() {
        synchronized(lock) {
            armed = false
        }
    }

    /** Reset all state for a brand new call. */
    fun reset() {
        synchronized(lock) {
            armed = false
            lastVoiceAtMs = 0L
            pausedUntilMs = 0L
            promptSent = false
            hangupSent = false
            sawCallerSpeech = false
            consecutiveSpeechFrames = 0
        }
    }

    /** Call when the user taps/types in the custom reply field so dead air won't hang up mid-sentence. */
    fun pauseForTyping(durationMs: Long = 6_000L, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            pausedUntilMs = maxOf(pausedUntilMs, nowMs + durationMs)
            lastVoiceAtMs = maxOf(lastVoiceAtMs, nowMs)
        }
    }

    /** Call when the user sends a manual reply or chip (fresh turn). */
    fun onUserReplied(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            armed = false
            promptSent = false
            lastVoiceAtMs = nowMs
        }
    }

    /** Feed a 16 kHz mono PCM16 downlink frame. Returns the action to trigger, if any. */
    fun onDownlinkPcm(
        pcm16k: ByteArray,
        liveVoicemailMode: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Action {
        val frames = pcm16k.size / 2
        if (frames <= 0) return Action.NONE

        var sumSq = 0.0
        for (i in 0 until frames) {
            val s = ((pcm16k[2 * i].toInt() and 0xff) or (pcm16k[2 * i + 1].toInt() shl 8)).toShort()
            sumSq += s.toDouble() * s.toDouble()
        }
        val rms = sqrt(sumSq / frames)

        synchronized(lock) {
            if (rms >= speechRmsThreshold) {
                consecutiveSpeechFrames++
                if (consecutiveSpeechFrames >= minSpeechFrames) {
                    sawCallerSpeech = true
                    lastVoiceAtMs = nowMs
                    // Caller answered our prompt — reset prompt flag so future pauses behave naturally
                    if (promptSent && !liveVoicemailMode) {
                        promptSent = false
                    }
                    return Action.NONE
                }
            } else {
                consecutiveSpeechFrames = 0
            }

            if (!armed || hangupSent || nowMs < pausedUntilMs) {
                return Action.NONE
            }

            val silentFor = nowMs - lastVoiceAtMs
            if (liveVoicemailMode) {
                if (sawCallerSpeech && silentFor >= voicemailEndSilenceMs) {
                    hangupSent = true
                    return Action.AUTO_HANGUP
                }
                return Action.NONE
            }

            return when {
                !promptSent && silentFor >= firstSilenceMs -> {
                    promptSent = true
                    armed = false // wait until prompt finishes & drains before re-arming
                    Action.PROMPT_CALLER
                }
                promptSent && silentFor >= hangupSilenceMs -> {
                    hangupSent = true
                    Action.AUTO_HANGUP
                }
                else -> Action.NONE
            }
        }
    }
}
