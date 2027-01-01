package dev.afterbeep.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppSettings(
    val enabled: Boolean = true,
    val ringSeconds: Int = 15,
    val maxSeconds: Int = 120,
    val silenceLocal: Boolean = true,
    val starredRingThrough: Boolean = false,
    val autoStart: Boolean = true,
    val paired: Boolean = false,
    val onboarded: Boolean = false,
    /** True after a successful start until the user taps Stop — lets us notice the engine dying. */
    val engineWanted: Boolean = false,
    val statusNotification: Boolean = true,
    /** Engine rejects every "Allow debugging?" prompt; new computers only via Wireless-debugging pairing code. */
    val lockDebugging: Boolean = true,
    /** Opt-in: auto-decline India TRAI 140- telemarketing prefixes immediately. */
    val autoDeclineTrai140: Boolean = false,
    /** Opt-in: tag India TRAI 1600- transactional/bank calls during screening. */
    val tagTrai1600: Boolean = false,
    /** Opt-in: show a Pixel-style "Screen call" button while ringing instead of auto-screening. */
    val manualScreenOffer: Boolean = false,
    /** Opt-in: route unknown numbers through the Stage 1 duplex bridge for live screening. */
    val liveScreenUnknown: Boolean = false,
    /** Opt-in: also live-screen saved (non-starred) contacts. */
    val liveScreenKnown: Boolean = false,
    /** Screening sheet visual theme: "coloros" (pure neutral glass, default) or "afterbeep" (warm brand). */
    val screeningSheetStyle: String = "coloros",
    /** Leading comfort-noise pad before each TTS/reply utterance (ms) to wake modem DTX/AGC. */
    val ttsLeadPadMs: Int = 100,
    /** Keepalive/pad comfort-noise amplitude in LSB (0 = digital zero, 4 ≈ -78 dBFS, 64 ≈ -54 dBFS). */
    val comfortNoiseLsb: Int = 4,
    /** Dedicated live-screening opening prompt (separate from voicemail greeting.wav). */
    val screeningOpenerText: String = DEFAULT_SCREENING_OPENER,
    /** Opt-in: custom greeting/opener text for saved contacts (blank = use default). */
    val knownGreetingText: String = "",
    /** Opt-in: custom greeting/opener text for unknown callers (blank = use default). */
    val unknownGreetingText: String = "",
    /** JSON array of specific saved-contact numbers to auto-screen even when liveScreenKnown is off. */
    val liveScreenContactsJson: String = "[]",
    /** JSON array of explicitly allowed number tails (e.g. via 1-tap Allow on Blocked cards). */
    val allowlistNumbersJson: String = "[]",
    /** JSON object mapping 10-digit number tail -> custom clip filename under clips/. */
    val contactClipsJson: String = "{}",
    /** Rich metadata per contact clip: tail -> { file, name, script, updatedAt }. */
    val contactClipsMetaJson: String = "{}",
    /** Per-group offline voicemail fallback after ringSeconds (matches Option A Intercept UI). */
    val unknownVoicemail: Boolean = true,
    val knownVoicemail: Boolean = true,
    /** Dead-air prompt during live screening (default: 10 s silence -> 1x prompt -> 6 s hangup). */
    val deadAirPromptEnabled: Boolean = true,
    val deadAirPromptSeconds: Int = 10,
    val deadAirHangupSeconds: Int = 6,
    /** Opt-in: play synthetic ring on alarm stream so it stays loud during active calls. */
    val boostSyntheticRing: Boolean = false,
    /** Opt-in: block screenshots & hide live screening screen from recents (FLAG_SECURE). */
    val flagSecureScreening: Boolean = false,
    /** OS-native Android 14+ offline language detection (en-IN, hi-IN, kn-IN, te-IN). */
    val multilingualLocalStt: Boolean = true,
    /** Offline ICU romanization for Indic scripts (e.g., Devanagari/Kannada/Telugu -> Latin). */
    val romanizeLocalTranscript: Boolean = true,
    /** Opt-in: Phase 4 BYO-key Gemini intelligence (strictly OFF by default). */
    val cloudIntelligenceEnabled: Boolean = false,
    val cloudDynamicChips: Boolean = true,
    val cloudInboxSummary: Boolean = true,
    /** Opt-in: Phase 4 Part B WebSocket STT (gemini-transcribe-live-1, falls back to local). */
    val cloudLiveSttEnabled: Boolean = false,
    /** Opt-in: Phase 4 Batch 3 autonomous AI receptionist (gemini-4-live native audio). */
    val cloudAutonomousEnabled: Boolean = false,
    /** Selected Gemini Live prebuilt voice name (Kore, Puck, Aoede, Charon, Fenrir). */
    val cloudLiveVoice: String = "Kore",
    /** Selected Gemini Live model (gemini-4-live default, optional gemini-live-duplex-1 / gemini-live-1). */
    val cloudLiveModel: String = "gemini-4-live",
    /** Optional custom system prompt for the autonomous AI receptionist (blank = default). */
    val cloudAgentPrompt: String = "",
    /** Optional separate system prompt for saved contacts when cloudUnknownOnly is off. */
    val cloudAgentKnownPrompt: String = "",
    /** Optional custom turn-1 opening instruction for Gemini Live (blank = default). */
    val cloudAgentOpeningPrompt: String = "",
    /** Optional separate turn-1 opening instruction for saved contacts (blank = same as unknown). */
    val cloudAgentKnownOpeningPrompt: String = "",
    /** Automatically detect and respond in whatever language the caller speaks. */
    val cloudAgentAutoLangMatch: Boolean = true,
    /** Hard cap for autonomous AI receptionist session duration (1-10 minutes). */
    val cloudAgentMaxMinutes: Int = 5,
    /** Opt-in: flip answered Call Log row (type=1) to Missed (type=3) for voicemail/unanswered screened calls. */
    val markVoicemailAsMissed: Boolean = false,
    /** Opt-in: insert saved voicemails via VoicemailContract (visible in Google Phone dialer Voicemail tab). */
    val syncVoicemailsToCallLog: Boolean = false,
    /** Hard default: saved contacts stay 100% local unless explicitly opted out via risk dialog. */
    val cloudUnknownOnly: Boolean = true,
    val greetingText: String = DEFAULT_GREETING,
) {
    companion object {
        const val DEFAULT_GREETING =
            "Hi, you've reached me. I can't take your call right now, but leave a message after the beep and I'll get back to you."
        const val DEFAULT_SCREENING_OPENER =
            "Hi, could you tell me your name and why you're calling?"
    }
}

class SettingsStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("afterbeep", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()

    private fun load() = AppSettings(
        enabled = prefs.getBoolean("enabled", true),
        ringSeconds = prefs.getInt("ringSeconds", 15),
        maxSeconds = prefs.getInt("maxSeconds", 120),
        silenceLocal = prefs.getBoolean("silenceLocal", true),
        starredRingThrough = prefs.getBoolean("starredRingThrough", false),
        autoStart = prefs.getBoolean("autoStart", true),
        paired = prefs.getBoolean("paired", false),
        onboarded = prefs.getBoolean("onboarded", false),
        engineWanted = prefs.getBoolean("engineWanted", false),
        statusNotification = prefs.getBoolean("statusNotification", true),
        lockDebugging = prefs.getBoolean("lockDebugging", true),
        autoDeclineTrai140 = prefs.getBoolean("autoDeclineTrai140", false),
        tagTrai1600 = prefs.getBoolean("tagTrai1600", false),
        manualScreenOffer = prefs.getBoolean("manualScreenOffer", false),
        liveScreenUnknown = prefs.getBoolean("liveScreenUnknown", false),
        liveScreenKnown = prefs.getBoolean("liveScreenKnown", false),
        screeningSheetStyle = prefs.getString("screeningSheetStyle", "coloros") ?: "coloros",
        ttsLeadPadMs = prefs.getInt("ttsLeadPadMs", 100).coerceIn(0, 300),
        comfortNoiseLsb = prefs.getInt("comfortNoiseLsb", 4).coerceIn(0, 64),
        screeningOpenerText = prefs.getString("screeningOpenerText", AppSettings.DEFAULT_SCREENING_OPENER)
            ?: AppSettings.DEFAULT_SCREENING_OPENER,
        knownGreetingText = prefs.getString("knownGreetingText", "") ?: "",
        unknownGreetingText = prefs.getString("unknownGreetingText", "") ?: "",
        liveScreenContactsJson = prefs.getString("liveScreenContactsJson", "[]") ?: "[]",
        allowlistNumbersJson = prefs.getString("allowlistNumbersJson", "[]") ?: "[]",
        contactClipsJson = prefs.getString("contactClipsJson", "{}") ?: "{}",
        contactClipsMetaJson = prefs.getString("contactClipsMetaJson", "{}") ?: "{}",
        unknownVoicemail = prefs.getBoolean("unknownVoicemail", prefs.getBoolean("enabled", true)),
        knownVoicemail = prefs.getBoolean("knownVoicemail", prefs.getBoolean("enabled", true)),
        deadAirPromptEnabled = prefs.getBoolean("deadAirPromptEnabled", true),
        deadAirPromptSeconds = prefs.getInt("deadAirPromptSeconds", 10).coerceIn(4, 25),
        deadAirHangupSeconds = prefs.getInt("deadAirHangupSeconds", 6).coerceIn(3, 20),
        boostSyntheticRing = prefs.getBoolean("boostSyntheticRing", false),
        flagSecureScreening = prefs.getBoolean("flagSecureScreening", false),
        multilingualLocalStt = prefs.getBoolean("multilingualLocalStt", true),
        romanizeLocalTranscript = prefs.getBoolean("romanizeLocalTranscript", true),
        cloudIntelligenceEnabled = prefs.getBoolean("cloudIntelligenceEnabled", false),
        cloudDynamicChips = prefs.getBoolean("cloudDynamicChips", true),
        cloudInboxSummary = prefs.getBoolean("cloudInboxSummary", true),
        cloudLiveSttEnabled = prefs.getBoolean("cloudLiveSttEnabled", false),
        cloudAutonomousEnabled = prefs.getBoolean("cloudAutonomousEnabled", false),
        cloudLiveVoice = prefs.getString("cloudLiveVoice", "Kore") ?: "Kore",
        cloudLiveModel = prefs.getString("cloudLiveModel", "gemini-4-live") ?: "gemini-4-live",
        cloudAgentPrompt = prefs.getString("cloudAgentPrompt", "") ?: "",
        cloudAgentKnownPrompt = prefs.getString("cloudAgentKnownPrompt", "") ?: "",
        cloudAgentOpeningPrompt = prefs.getString("cloudAgentOpeningPrompt", "") ?: "",
        cloudAgentKnownOpeningPrompt = prefs.getString("cloudAgentKnownOpeningPrompt", "") ?: "",
        cloudAgentAutoLangMatch = prefs.getBoolean("cloudAgentAutoLangMatch", true),
        cloudAgentMaxMinutes = prefs.getInt("cloudAgentMaxMinutes", 5).coerceIn(1, 10),
        markVoicemailAsMissed = prefs.getBoolean("markVoicemailAsMissed", false),
        syncVoicemailsToCallLog = prefs.getBoolean("syncVoicemailsToCallLog", false),
        cloudUnknownOnly = prefs.getBoolean("cloudUnknownOnly", true),
        greetingText = prefs.getString("greetingText", AppSettings.DEFAULT_GREETING) ?: AppSettings.DEFAULT_GREETING,
    )

    fun update(block: (AppSettings) -> AppSettings) {
        val s = block(_state.value)
        prefs.edit()
            .putBoolean("enabled", s.enabled)
            .putInt("ringSeconds", s.ringSeconds)
            .putInt("maxSeconds", s.maxSeconds)
            .putBoolean("silenceLocal", s.silenceLocal)
            .putBoolean("starredRingThrough", s.starredRingThrough)
            .putBoolean("autoStart", s.autoStart)
            .putBoolean("paired", s.paired)
            .putBoolean("onboarded", s.onboarded)
            .putBoolean("engineWanted", s.engineWanted)
            .putBoolean("statusNotification", s.statusNotification)
            .putBoolean("lockDebugging", s.lockDebugging)
            .putBoolean("autoDeclineTrai140", s.autoDeclineTrai140)
            .putBoolean("tagTrai1600", s.tagTrai1600)
            .putBoolean("manualScreenOffer", s.manualScreenOffer)
            .putBoolean("liveScreenUnknown", s.liveScreenUnknown)
            .putBoolean("liveScreenKnown", s.liveScreenKnown)
            .putString("screeningSheetStyle", s.screeningSheetStyle)
            .putInt("ttsLeadPadMs", s.ttsLeadPadMs)
            .putInt("comfortNoiseLsb", s.comfortNoiseLsb)
            .putString("screeningOpenerText", s.screeningOpenerText)
            .putString("knownGreetingText", s.knownGreetingText)
            .putString("unknownGreetingText", s.unknownGreetingText)
            .putString("liveScreenContactsJson", s.liveScreenContactsJson)
            .putString("allowlistNumbersJson", s.allowlistNumbersJson)
            .putString("contactClipsJson", s.contactClipsJson)
            .putString("contactClipsMetaJson", s.contactClipsMetaJson)
            .putBoolean("unknownVoicemail", s.unknownVoicemail)
            .putBoolean("knownVoicemail", s.knownVoicemail)
            .putBoolean("deadAirPromptEnabled", s.deadAirPromptEnabled)
            .putInt("deadAirPromptSeconds", s.deadAirPromptSeconds)
            .putInt("deadAirHangupSeconds", s.deadAirHangupSeconds)
            .putBoolean("boostSyntheticRing", s.boostSyntheticRing)
            .putBoolean("flagSecureScreening", s.flagSecureScreening)
            .putBoolean("multilingualLocalStt", s.multilingualLocalStt)
            .putBoolean("romanizeLocalTranscript", s.romanizeLocalTranscript)
            .putBoolean("cloudIntelligenceEnabled", s.cloudIntelligenceEnabled)
            .putBoolean("cloudDynamicChips", s.cloudDynamicChips)
            .putBoolean("cloudInboxSummary", s.cloudInboxSummary)
            .putBoolean("cloudLiveSttEnabled", s.cloudLiveSttEnabled)
            .putBoolean("cloudAutonomousEnabled", s.cloudAutonomousEnabled)
            .putString("cloudLiveVoice", s.cloudLiveVoice)
            .putString("cloudLiveModel", s.cloudLiveModel)
            .putString("cloudAgentPrompt", s.cloudAgentPrompt)
            .putString("cloudAgentKnownPrompt", s.cloudAgentKnownPrompt)
            .putString("cloudAgentOpeningPrompt", s.cloudAgentOpeningPrompt)
            .putString("cloudAgentKnownOpeningPrompt", s.cloudAgentKnownOpeningPrompt)
            .putBoolean("cloudAgentAutoLangMatch", s.cloudAgentAutoLangMatch)
            .putInt("cloudAgentMaxMinutes", s.cloudAgentMaxMinutes)
            .putBoolean("markVoicemailAsMissed", s.markVoicemailAsMissed)
            .putBoolean("syncVoicemailsToCallLog", s.syncVoicemailsToCallLog)
            .putBoolean("cloudUnknownOnly", s.cloudUnknownOnly)
            .putString("greetingText", s.greetingText)
            .apply()
        _state.value = s
    }
}
