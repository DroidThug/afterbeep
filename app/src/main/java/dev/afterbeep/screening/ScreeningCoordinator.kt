package dev.afterbeep.screening

import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import dev.afterbeep.TriageApp
import dev.afterbeep.cloud.CloudKeyStore
import dev.afterbeep.cloud.GeminiLiveAgentClient
import dev.afterbeep.cloud.GeminiLiveSttClient
import dev.afterbeep.cloud.GeminiTextClient
import dev.afterbeep.data.AppSettings
import dev.afterbeep.data.Voicemail
import dev.afterbeep.engine.bridge.BridgeEvent
import dev.afterbeep.engine.routing.CallRouter
import dev.afterbeep.ui.ScreeningActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicReference

data class TranscriptLine(
    val fromCaller: Boolean,
    val text: String,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class QuickReplyChip(
    val id: String,
    val label: String,
    val spokenText: String,
)

enum class ScreeningPhase { IDLE, RINGING_OFFER, ANSWERING, GREETING, LISTENING, SPEAKING }

data class ScreeningUiState(
    val active: Boolean = false,
    val startedAtMs: Long = 0L,
    val callerNumber: String = "",
    val callerName: String? = null,
    val isTrai1600: Boolean = false,
    val phase: ScreeningPhase = ScreeningPhase.IDLE,
    val transcript: List<TranscriptLine> = emptyList(),
    val partialText: String = "",
    val earPeekEnabled: Boolean = false,
    val chimeInEnabled: Boolean = false,
    val syntheticRinging: Boolean = false,
    val liveVoicemailMode: Boolean = false,
    val autonomousActive: Boolean = false,
    val isOutbound: Boolean = false,
    val outboundGoal: String = "",
    val chips: List<QuickReplyChip> = emptyList(),
) {
    val displayName: String get() = callerName ?: callerNumber.ifBlank { "Unknown caller" }
}

/**
 * Coordinates live call screening between the shell BridgeClient, LiveTranscriber,
 * QuickReplyEngine, ScreeningService notification, and ScreeningActivity.
 */
class ScreeningCoordinator(private val app: TriageApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bridge get() = app.engine.bridge
    private val repo get() = app.repository
    private val replies = QuickReplyEngine(
        ctx = app,
        bridge = bridge,
        leadPadMsProvider = { repo.settings.state.value.ttsLeadPadMs },
        comfortNoiseLsbProvider = { repo.settings.state.value.comfortNoiseLsb },
        onUplink16k = { pcm16k -> recorderRef.get()?.pushUplink16k(pcm16k) },
        onUplinkFlush = { recorderRef.get()?.clearUplink() },
    )
    private val repliesDir: File get() = File(repo.dataDir, "replies").also { it.mkdirs() }
    private val clipsDir: File get() = File(repo.dataDir, "clips").also { it.mkdirs() }
    private val knownGreetingWav: File get() = File(repo.dataDir, "known_greeting.wav")
    private val unknownGreetingWav: File get() = File(repo.dataDir, "unknown_greeting.wav")
    private val screeningOpenerWav: File get() = File(repo.dataDir, "screening_opener.wav")
    private val silenceMonitor = SilenceMonitor(
        firstSilenceMsProvider = { repo.settings.state.value.deadAirPromptSeconds * 1000L },
        hangupSilenceMsProvider = { repo.settings.state.value.deadAirHangupSeconds * 1000L },
    )
    val cloudKeyStore = CloudKeyStore(app)
    private val geminiClient = GeminiTextClient()
    @Volatile private var chipJob: Job? = null
    @Volatile private var liveSttClient: GeminiLiveSttClient? = null
    @Volatile private var liveAgentClient: GeminiLiveAgentClient? = null
    @Volatile private var agentSummaryOverride: String? = null
    @Volatile private var agentCategoryOverride: String? = null
    @Volatile private var pendingHangupJob: Job? = null
    @Volatile private var pendingHangupToolId: String? = null
    private var agentCapJob: Job? = null
    private val urgentRingFired = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _state = MutableStateFlow(ScreeningUiState())
    val state: StateFlow<ScreeningUiState> = _state.asStateFlow()

    private val ringLock = Any()
    private val recorderRef = AtomicReference<StereoWaveRecorder?>(null)
    @Volatile private var transcriber: LiveTranscriber? = null
    @Volatile private var syntheticRingtone: Ringtone? = null
    @Volatile private var syntheticVibrator: Vibrator? = null
    @Volatile private var isManualSession = false
    @Volatile private var startedAsVoicemail = false
    private var partialTimeoutJob: Job? = null
    @Volatile private var lastChipSpoken: String? = null
    @Volatile private var lastChipAtMs: Long = 0L
    @Volatile private var awaitingDrainEpoch: Int? = null
    @Volatile private var lastDrainedEpoch: Int = 0
    private var drainFallbackJob: Job? = null

    private fun isEchoGateClosed(): Boolean = replies.isStreaming || awaitingDrainEpoch != null

    private fun clearDrainWait() {
        drainFallbackJob?.cancel()
        drainFallbackJob = null
        awaitingDrainEpoch = null
    }

    private fun markSpeechDone(onSettled: () -> Unit) {
        val epoch = bridge.currentEpoch
        if (lastDrainedEpoch >= epoch) {
            clearDrainWait()
            onSettled()
            return
        }
        awaitingDrainEpoch = epoch
        drainFallbackJob?.cancel()
        drainFallbackJob = scope.launch {
            delay(500)
            if (awaitingDrainEpoch == epoch) {
                awaitingDrainEpoch = null
                onSettled()
            }
        }
    }

    val defaultChips = listOf(
        QuickReplyChip("name", "Ask name", "Could you share your name, please?"),
        QuickReplyChip("voicemail", "Take a message", "I can't pick up right now—please leave a message and I'll get back to you."),
        QuickReplyChip("gate", "Leave at gate", "Please leave it at the security gate. Thank you."),
        QuickReplyChip("callback", "I'll call back", "I can't talk right now, I'll call you back shortly."),
        QuickReplyChip("urgent", "Is it urgent?", "I'm busy at the moment. Is this urgent?"),
    )

    init {
        // Connect bridge only when live screening or manual screen offer is enabled (zero idle overhead otherwise)
        scope.launch {
            repo.settings.state.collect { s ->
                val wantBridge = s.manualScreenOffer || s.liveScreenUnknown || s.liveScreenKnown ||
                    s.unknownVoicemail || s.knownVoicemail || s.liveScreenContactsJson.length > 2
                if (wantBridge) bridge.start() else bridge.stop()
            }
        }
        scope.launch {
            bridge.controlEvents.collect { ev -> handleEvent(ev) }
        }
        scope.launch {
            bridge.downlinkPcm.collect { pcm ->
                val gateOpen = !isEchoGateClosed()
                // Always clock StereoWaveRecorder continuously; only latch caller speech when echo gate is open
                recorderRef.get()?.onDownlink16k(pcm, detectSpeech = gateOpen)
                // Always feed liveAgentClient even while AI speaks so Gemini Live native barge-in works
                val agent = liveAgentClient
                if (agent != null) {
                    agent.feedPcm(pcm)
                } else if (gateOpen) {
                    val cloudStt = liveSttClient
                    if (cloudStt != null) cloudStt.feedPcm(pcm) else transcriber?.feedPcm(pcm)
                    handleSilenceAction(silenceMonitor.onDownlinkPcm(pcm, _state.value.liveVoicemailMode))
                }
            }
        }
    }

    private fun handleEvent(ev: BridgeEvent) {
        when (ev) {
            is BridgeEvent.CallRinging -> onCallRinging(ev.number, ev.manualOffer, ev.voicemailMode)
            is BridgeEvent.CallAnswered -> onCallAnswered()
            is BridgeEvent.DownlinkPcm -> {
                val gateOpen = !isEchoGateClosed()
                recorderRef.get()?.onDownlink16k(ev.pcm, detectSpeech = gateOpen)
                if (gateOpen) {
                    transcriber?.feedPcm(ev.pcm)
                    handleSilenceAction(silenceMonitor.onDownlinkPcm(ev.pcm, _state.value.liveVoicemailMode))
                }
            }
            is BridgeEvent.UplinkDrained -> {
                if (ev.epoch > lastDrainedEpoch) lastDrainedEpoch = ev.epoch
                if (awaitingDrainEpoch != null && ev.epoch >= (awaitingDrainEpoch ?: 0)) {
                    clearDrainWait()
                    _state.update { if (it.active && (it.phase == ScreeningPhase.GREETING || it.phase == ScreeningPhase.SPEAKING)) it.copy(phase = ScreeningPhase.LISTENING) else it }
                    if (_state.value.active && !_state.value.chimeInEnabled) silenceMonitor.arm()
                }
            }
            is BridgeEvent.CallEnded -> onCallEnded()
        }
    }

    private fun onCallRinging(number: String, manualOffer: Boolean, voicemailMode: Boolean = false) {
        isManualSession = manualOffer
        startedAsVoicemail = voicemailMode
        val digits = CallRouter.normalizeIndiaDigits(number)
        val is1600 = repo.settings.state.value.tagTrai1600 && CallRouter.isTrai1600Service(digits)
        val name = repo.lookupName(number)
        _state.value = ScreeningUiState(
            active = true,
            startedAtMs = System.currentTimeMillis(),
            callerNumber = number,
            callerName = name,
            isTrai1600 = is1600,
            phase = if (manualOffer) ScreeningPhase.RINGING_OFFER else ScreeningPhase.ANSWERING,
            liveVoicemailMode = voicemailMode,
            chips = defaultChips,
        )
        replies.warmUpTts()
        ScreeningService.start(app)
        if (!manualOffer) {
            bridge.answerCall(silenceLocal = repo.settings.state.value.silenceLocal)
        }
    }

    /** Called when the user taps the Pixel-style "Screen call" notification button while ringing. */
    fun acceptManualScreening() {
        val cur = _state.value
        if (!cur.active || cur.phase != ScreeningPhase.RINGING_OFFER) return
        _state.update { it.copy(phase = ScreeningPhase.ANSWERING, startedAtMs = System.currentTimeMillis()) }
        ScreeningService.updateNotification(app)
        bridge.answerCall(silenceLocal = repo.settings.state.value.silenceLocal)
    }

    /** Initiates an outbound Duplex-style AI call via the uid 2000 daemon + Gemini Live. */
    fun startOutboundAiCall(number: String, goal: String): String? {
        val cleanNum = number.trim().filter { it.isDigit() || it == '+' }
        val cleanGoal = goal.trim()
        if (cleanNum.length < 3) return "Enter a valid phone number."
        if (cleanGoal.isEmpty()) return "Enter what you want the AI to do."
        if (!bridge.connected.value) return "Engine bridge is offline. Start Triage engine first."
        if (!cloudKeyStore.hasKey()) return "Add a Gemini API key in Rules → Screening & Audio first."
        if (_state.value.active) return "A call session is already active."

        startedAsVoicemail = false
        isManualSession = false
        silenceMonitor.reset()
        stopCloudSockets()
        agentSummaryOverride = null
        agentCategoryOverride = null
        pendingHangupToolId = null
        urgentRingFired.set(false)

        val resolvedName = repo.lookupName(cleanNum)
        _state.value = ScreeningUiState(
            active = true,
            startedAtMs = System.currentTimeMillis(),
            callerNumber = cleanNum,
            callerName = resolvedName,
            isTrai1600 = false,
            phase = ScreeningPhase.ANSWERING,
            autonomousActive = true,
            isOutbound = true,
            outboundGoal = cleanGoal,
            chips = defaultChips,
        )
        ScreeningService.start(app)
        launchScreeningSheet()
        bridge.placeOutboundCall(cleanNum)
        return null
    }

    private fun onCallAnswered() {
        val cur = _state.value
        val settings = repo.settings.state.value
        _state.update { it.copy(phase = ScreeningPhase.GREETING) }
        recorderRef.getAndSet(
            StereoWaveRecorder(
                inboxDir = repo.inboxDir,
                callerNumber = cur.callerNumber,
                startedAtMs = if (cur.startedAtMs > 0L) cur.startedAtMs else System.currentTimeMillis(),
            )
        )?.discard()
        silenceMonitor.reset()
        stopCloudSockets()
        agentSummaryOverride = null
        agentCategoryOverride = null
        pendingHangupToolId = null
        urgentRingFired.set(false)
        val isKnown = cur.callerName != null
        val allowCloud = settings.cloudIntelligenceEnabled &&
            cloudKeyStore.hasKey() &&
            (!settings.cloudUnknownOnly || !isKnown)

        ScreeningService.updateNotification(app)
        launchScreeningSheet()
        // ColorOS InCallActivity re-fronts itself on RINGING -> ACTIVE; re-fire once after ~450 ms to stay on top
        scope.launch {
            delay(450)
            if (_state.value.active) launchScreeningSheet()
        }

        // Outbound Duplex-style AI call: always route to Gemini Live with the user's goal prompt.
        if (cur.isOutbound) {
            val apiKey = cloudKeyStore.get()
            if (apiKey != null) {
                startLiveAgentSession(
                    cur = cur,
                    settings = settings,
                    isKnown = isKnown,
                    apiKey = apiKey,
                    modelId = settings.cloudLiveModel,
                    allowModelFallback = settings.cloudLiveModel != dev.afterbeep.cloud.GeminiLiveAgentClient.DEFAULT_MODEL,
                )
            } else {
                android.util.Log.w("Triage", "Outbound AI call missing API key -> hanging up")
                hangup()
            }
            return
        }

        // Batch 3: Opt-in Autonomous AI Receptionist (selected Live model, auto-fallback to gemini-4-live -> local)
        if (!cur.liveVoicemailMode && allowCloud && settings.cloudAutonomousEnabled) {
            val apiKey = cloudKeyStore.get()
            if (apiKey != null) {
                startLiveAgentSession(
                    cur = cur,
                    settings = settings,
                    isKnown = isKnown,
                    apiKey = apiKey,
                    modelId = settings.cloudLiveModel,
                    allowModelFallback = settings.cloudLiveModel != dev.afterbeep.cloud.GeminiLiveAgentClient.DEFAULT_MODEL,
                )
                return
            }
        }

        // Part B: Opt-in WebSocket Live STT (gemini-transcribe-live-1) with automatic fallback to local
        if (allowCloud && settings.cloudLiveSttEnabled) {
            val apiKey = cloudKeyStore.get()
            if (apiKey != null) {
                val stt = GeminiLiveSttClient(
                    apiKey = apiKey,
                    romanizeEnabled = settings.romanizeLocalTranscript,
                    onPartial = { partial ->
                        partialTimeoutJob?.cancel()
                        _state.update { it.copy(partialText = partial) }
                    },
                    onFinal = { text ->
                        partialTimeoutJob?.cancel()
                        _state.update {
                            it.copy(
                                transcript = it.transcript + TranscriptLine(fromCaller = true, text = text),
                                partialText = "",
                            )
                        }
                        ScreeningService.updateNotification(app)
                        maybeRefreshDynamicChips()
                    },
                    onFirstSpeech = { startSyntheticRing() },
                    onFallback = { reason ->
                        android.util.Log.w("Triage", "LiveSTT fallback to local SpeechRecognizer: $reason")
                        liveSttClient = null
                        if (_state.value.active) startLocalTranscriber(settings)
                    },
                )
                liveSttClient = stt
                stt.start()
                playScreeningOpener(cur, settings, isKnown)
                return
            }
        }

        startLocalSttAndOpener(cur, settings, isKnown)
    }

    private fun startLiveAgentSession(
        cur: ScreeningUiState,
        settings: AppSettings,
        isKnown: Boolean,
        apiKey: String,
        modelId: String,
        allowModelFallback: Boolean,
    ) {
        _state.update { it.copy(autonomousActive = true, phase = ScreeningPhase.LISTENING) }
        lateinit var agent: GeminiLiveAgentClient
        agent = GeminiLiveAgentClient(
            apiKey = apiKey,
            romanizeEnabled = settings.romanizeLocalTranscript,
            isTrai1600 = cur.isTrai1600,
            voiceName = settings.cloudLiveVoice,
            modelId = modelId,
            customSystemPrompt = if (cur.isOutbound) {
                buildString {
                    append("You are making an outbound phone call on behalf of the user. ")
                    append("Goal: ").append(cur.outboundGoal).append(" ")
                    append("Wait quietly until the other person actually picks up and speaks first (ignore ringing tones/beeps). ")
                    append("Once they answer and say hello, sound like a calm, polite, real person speaking casual Indian English — keep replies to 1-2 short sentences. ")
                    append("Never share OTPs, PINs, card numbers, passwords, or agree to unexpected payments. ")
                    append("Call ring_user_urgent(reason) if the other party needs the user live, ")
                    append("or hang_up(summary, category) once the goal is completed or politely wrapped up.")
                }
            } else if (isKnown) {
                settings.cloudAgentKnownPrompt.ifBlank { settings.cloudAgentPrompt }
            } else {
                settings.cloudAgentPrompt
            },
            customOpeningTurn = if (cur.isOutbound) {
                ""
            } else if (isKnown) {
                settings.cloudAgentKnownOpeningPrompt.ifBlank { settings.cloudAgentOpeningPrompt }
            } else {
                settings.cloudAgentOpeningPrompt
            },
            autoMatchLanguage = settings.cloudAgentAutoLangMatch,
            setupTimeoutMs = if (allowModelFallback) {
                dev.afterbeep.cloud.GeminiLiveAgentClient.FALLBACK_SETUP_TIMEOUT_MS
            } else {
                dev.afterbeep.cloud.GeminiLiveAgentClient.SETUP_TIMEOUT_MS
            },
            sendOpeningOnSetup = !cur.isOutbound,
            allowTakeMessageTool = !cur.isOutbound,
            onCallerTranscript = { text, isFinal ->
                if (isFinal) {
                    _state.update {
                        it.copy(
                            transcript = it.transcript + TranscriptLine(fromCaller = true, text = text),
                            partialText = "",
                        )
                    }
                    ScreeningService.updateNotification(app)
                } else {
                    _state.update { it.copy(partialText = text) }
                }
            },
            onAssistantTranscript = { text ->
                _state.update {
                    it.copy(
                        transcript = it.transcript + TranscriptLine(fromCaller = false, text = text),
                    )
                }
            },
            onAudioChunk24k = { pcm24k ->
                if (_state.value.active && !_state.value.chimeInEnabled) {
                    _state.update { it.copy(phase = ScreeningPhase.SPEAKING) }
                    replies.enqueueLiveAudio24k(pcm24k, bridge.currentEpoch)
                }
            },
            onBargeInInterrupt = {
                pendingHangupJob?.cancel()
                pendingHangupJob = null
                pendingHangupToolId = null
                agentSummaryOverride = null
                agentCategoryOverride = null
                clearDrainWait()
                replies.cancelAndFlush()
                _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
            },
            onToolCallCancelled = { id ->
                if (id == pendingHangupToolId) {
                    pendingHangupJob?.cancel()
                    pendingHangupJob = null
                    pendingHangupToolId = null
                    agentSummaryOverride = null
                    agentCategoryOverride = null
                }
            },
            onRingUrgent = { reason ->
                if (urgentRingFired.compareAndSet(false, true)) {
                    dev.afterbeep.cloud.GeminiLiveSttClient.logCloud("LiveAgent ring_user_urgent ($reason)")
                    _state.update {
                        it.copy(transcript = it.transcript + TranscriptLine(false, "(Ringing you — tap Answer Live)"))
                    }
                    ScreeningService.updateNotification(app)
                    startSyntheticRing(force = true)
                } else {
                    dev.afterbeep.cloud.GeminiLiveSttClient.logCloud("LiveAgent ring_user_urgent ignored (already rang)")
                }
            },
            onTakeMessage = {
                android.util.Log.i("Triage", "LiveAgent tool: take_message -> draining handoff then switching to passive voicemail")
                _state.update { it.copy(liveVoicemailMode = true) }
                scope.launch(Dispatchers.IO) {
                    val deadline = System.currentTimeMillis() + 4_000L
                    while (replies.isLiveQueueDraining && System.currentTimeMillis() < deadline && _state.value.active) {
                        delay(80)
                    }
                    delay(300L)
                    if (_state.value.active && _state.value.liveVoicemailMode) {
                        stopCloudSockets()
                        _state.update { it.copy(autonomousActive = false, phase = ScreeningPhase.LISTENING) }
                        startLocalTranscriber(settings)
                    }
                }
            },
            onHangUp = { toolId, summary, category ->
                android.util.Log.i("Triage", "LiveAgent tool: hang_up cat=$category (waiting for goodbye drain)")
                if (summary.isNotBlank()) agentSummaryOverride = summary
                agentCategoryOverride = category
                pendingHangupToolId = toolId
                pendingHangupJob?.cancel()
                pendingHangupJob = scope.launch(Dispatchers.IO) {
                    val deadline = System.currentTimeMillis() + 4_500L
                    while (replies.isLiveQueueDraining && System.currentTimeMillis() < deadline && _state.value.active) {
                        delay(80)
                    }
                    delay(500L)
                    if (_state.value.active) hangup()
                }
            },
            onFallback = { reason ->
                if (liveAgentClient !== agent) return@GeminiLiveAgentClient
                agentCapJob?.cancel()
                agentCapJob = null
                liveAgentClient = null
                replies.cancelAndFlush()
                val st = _state.value
                if (!st.active || st.chimeInEnabled || st.liveVoicemailMode) return@GeminiLiveAgentClient
                if (allowModelFallback) {
                    dev.afterbeep.cloud.GeminiLiveSttClient.logCloud(
                        "LiveAgent $modelId failed ($reason) -> falling back to ${dev.afterbeep.cloud.GeminiLiveAgentClient.DEFAULT_MODEL}"
                    )
                    startLiveAgentSession(
                        cur = cur,
                        settings = settings,
                        isKnown = isKnown,
                        apiKey = apiKey,
                        modelId = dev.afterbeep.cloud.GeminiLiveAgentClient.DEFAULT_MODEL,
                        allowModelFallback = false,
                    )
                } else if (cur.isOutbound) {
                    android.util.Log.w("Triage", "Outbound LiveAgent failed -> passive listen: $reason")
                    _state.update {
                        it.copy(
                            autonomousActive = false,
                            phase = ScreeningPhase.LISTENING,
                            transcript = it.transcript + TranscriptLine(false, "(AI unavailable — tap Take Over or Chime in)"),
                        )
                    }
                    startLocalTranscriber(settings)
                } else {
                    android.util.Log.w("Triage", "LiveAgent fallback to local screening: $reason")
                    _state.update { it.copy(autonomousActive = false) }
                    startLocalSttAndOpener(cur, settings, isKnown)
                }
            },
        )
        liveAgentClient = agent
        agent.start()
        // Configurable autonomous session cap to prevent stuck pocket-calls from burning quota
        val maxMinutes = settings.cloudAgentMaxMinutes.coerceIn(1, 10)
        agentCapJob = scope.launch {
            delay(maxMinutes * 60_000L)
            if (liveAgentClient != null && _state.value.active) {
                dev.afterbeep.cloud.GeminiLiveSttClient.logCloud("LiveAgent ${maxMinutes}m cap reached -> passive recording")
                stopCloudSockets()
                _state.update { it.copy(autonomousActive = false, liveVoicemailMode = true, phase = ScreeningPhase.LISTENING) }
            }
        }
    }

    private fun startLocalSttAndOpener(cur: ScreeningUiState, settings: AppSettings, isKnown: Boolean) {
        startLocalTranscriber(settings)
        playScreeningOpener(cur, settings, isKnown)
    }

    private fun startLocalTranscriber(settings: AppSettings) {
        transcriber?.stop()
        val tr = LiveTranscriber(
            ctx = app,
            onPartial = { partial ->
                partialTimeoutJob?.cancel()
                _state.update { it.copy(partialText = partial) }
                if (partial.isNotBlank()) {
                    partialTimeoutJob = scope.launch {
                        delay(2_500)
                        commitPendingPartial(refreshChips = true)
                    }
                }
            },
            onFinal = { text ->
                partialTimeoutJob?.cancel()
                _state.update {
                    it.copy(
                        transcript = it.transcript + TranscriptLine(fromCaller = true, text = text),
                        partialText = "",
                    )
                }
                ScreeningService.updateNotification(app)
                maybeRefreshDynamicChips()
            },
            onFirstSpeech = {
                // Once the caller starts answering, ring locally
                startSyntheticRing()
            },
            onCommitPartial = {
                commitPendingPartial(refreshChips = _state.value.active && !_state.value.liveVoicemailMode)
            },
            multilingualEnabled = settings.multilingualLocalStt,
            romanizeEnabled = settings.romanizeLocalTranscript,
        )
        transcriber = tr
        tr.start()
    }

    private fun playScreeningOpener(cur: ScreeningUiState, settings: AppSettings, isKnown: Boolean) {
        // Opener resolution: per-contact clip -> opt-in known/unknown text -> screening_opener.wav -> default text
        val tail = CallRouter.digitsTail(cur.callerNumber)
        val contactClipFile = runCatching {
            if (tail.isEmpty()) null
            else {
                val clipName = org.json.JSONObject(settings.contactClipsJson).optString(tail, "")
                if (clipName.isNotEmpty()) File(clipsDir, clipName).takeIf { it.exists() } else null
            }
        }.getOrNull()
        val groupWav = if (isKnown) {
            knownGreetingWav.takeIf { it.exists() }
        } else {
            unknownGreetingWav.takeIf { it.exists() }
        }
        val groupPrompt = if (isKnown) {
            settings.knownGreetingText.trim().takeIf { it.isNotEmpty() }
        } else {
            settings.unknownGreetingText.trim().takeIf { it.isNotEmpty() }
        }

        when {
            contactClipFile != null -> {
                _state.update { it.copy(transcript = it.transcript + TranscriptLine(false, "(Custom contact opener played)")) }
                replies.playWavFile(contactClipFile) {
                    markSpeechDone {
                        _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                        if (_state.value.active && !_state.value.chimeInEnabled) silenceMonitor.arm()
                    }
                }
            }
            groupWav != null -> {
                val label = groupPrompt ?: if (isKnown) "(Known contact greeting played)" else "(Unknown caller greeting played)"
                _state.update { it.copy(transcript = it.transcript + TranscriptLine(false, label)) }
                replies.playWavFile(groupWav) {
                    markSpeechDone {
                        _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                        if (_state.value.active && !_state.value.chimeInEnabled) silenceMonitor.arm()
                    }
                }
            }
            groupPrompt != null -> {
                _state.update { it.copy(transcript = it.transcript + TranscriptLine(false, groupPrompt)) }
                replies.speakText(groupPrompt) {
                    markSpeechDone {
                        _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                        if (_state.value.active && !_state.value.chimeInEnabled) silenceMonitor.arm()
                    }
                }
            }
            cur.liveVoicemailMode && repo.greetingFile.exists() -> {
                _state.update { it.copy(transcript = it.transcript + TranscriptLine(false, "(Voicemail greeting played)")) }
                replies.playWavFile(repo.greetingFile) {
                    markSpeechDone {
                        _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                        if (_state.value.active && !_state.value.chimeInEnabled) silenceMonitor.arm()
                    }
                }
            }
            screeningOpenerWav.exists() -> {
                _state.update { it.copy(transcript = it.transcript + TranscriptLine(false, "(Screening opener played)")) }
                replies.playWavFile(screeningOpenerWav) {
                    markSpeechDone {
                        _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                        if (_state.value.active) silenceMonitor.arm()
                    }
                }
            }
            else -> {
                val prompt = settings.screeningOpenerText.ifBlank { AppSettings.DEFAULT_SCREENING_OPENER }
                _state.update { it.copy(transcript = it.transcript + TranscriptLine(false, prompt)) }
                replies.speakText(prompt) {
                    markSpeechDone {
                        _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                        if (_state.value.active) silenceMonitor.arm()
                    }
                }
            }
        }
    }

    fun toggleEarPeek() {
        val next = !_state.value.earPeekEnabled
        stopSyntheticRing()
        bridge.setEarPeek(next)
        _state.update { it.copy(earPeekEnabled = next) }
        ScreeningService.updateNotification(app)
    }

    /** Temporarily unmute/mute the physical mic without ending screening ("Chime in"). */
    fun toggleChimeIn() {
        val next = !_state.value.chimeInEnabled
        stopSyntheticRing()
        if (next) {
            // Invariant: tapping Chime in kills any live AI/STT socket and flushes uplink immediately
            stopCloudSockets()
            clearDrainWait()
            replies.cancelAndFlush()
            silenceMonitor.disarm()
            if (_state.value.autonomousActive) {
                _state.update { it.copy(autonomousActive = false) }
            }
        } else {
            silenceMonitor.arm()
        }
        bridge.setMicMuted(!next)
        _state.update { it.copy(chimeInEnabled = next) }
        ScreeningService.updateNotification(app)
    }

    private fun commitPendingPartial(refreshChips: Boolean = false) {
        partialTimeoutJob?.cancel()
        partialTimeoutJob = null
        val pending = _state.value.partialText.trim()
        if (pending.isNotEmpty()) {
            _state.update {
                it.copy(
                    transcript = it.transcript + TranscriptLine(fromCaller = true, text = pending),
                    partialText = "",
                )
            }
            ScreeningService.updateNotification(app)
            if (refreshChips) maybeRefreshDynamicChips()
        }
    }

    fun sendQuickReply(chip: QuickReplyChip) {
        val now = System.currentTimeMillis()
        if (chip.spokenText == lastChipSpoken && now - lastChipAtMs < 1200L) return
        lastChipSpoken = chip.spokenText
        lastChipAtMs = now
        if (liveAgentClient != null) {
            liveAgentClient?.stop()
            liveAgentClient = null
            agentCapJob?.cancel()
            agentCapJob = null
            _state.update { it.copy(autonomousActive = false) }
        }
        stopSyntheticRing()
        clearDrainWait()
        silenceMonitor.onUserReplied()
        commitPendingPartial()
        val isVoicemailChip = chip.id == "voicemail"
        _state.update {
            it.copy(
                phase = ScreeningPhase.SPEAKING,
                liveVoicemailMode = it.liveVoicemailMode || isVoicemailChip,
                transcript = it.transcript + TranscriptLine(fromCaller = false, text = chip.spokenText),
            )
        }
        val recordedClip = File(repliesDir, "${chip.id}.wav")
        if (recordedClip.exists()) {
            replies.playWavFile(recordedClip) {
                markSpeechDone {
                    _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                    if (_state.value.active) silenceMonitor.arm()
                }
            }
        } else {
            replies.speakText(chip.spokenText) {
                markSpeechDone {
                    _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                    if (_state.value.active) silenceMonitor.arm()
                }
            }
        }
    }

    fun speakCustomText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val agent = liveAgentClient
        if (agent != null && _state.value.autonomousActive) {
            // Whisper guidance keeps Gemini Live's native voice active without ending autonomous mode
            if (agent.sendGuidance(clean)) {
                _state.update {
                    it.copy(transcript = it.transcript + TranscriptLine(fromCaller = false, text = "(Hint) $clean"))
                }
                return
            }
        }
        if (liveAgentClient != null) {
            liveAgentClient?.stop()
            liveAgentClient = null
            agentCapJob?.cancel()
            agentCapJob = null
            _state.update { it.copy(autonomousActive = false) }
        }
        stopSyntheticRing()
        clearDrainWait()
        silenceMonitor.onUserReplied()
        commitPendingPartial()
        _state.update {
            it.copy(
                phase = ScreeningPhase.SPEAKING,
                transcript = it.transcript + TranscriptLine(fromCaller = false, text = clean),
            )
        }
        replies.speakText(clean) {
            markSpeechDone {
                _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                if (_state.value.active) silenceMonitor.arm()
            }
        }
    }

    /** Hold off dead-air prompts/auto-hangup for 6 s while the user types a reply. */
    fun pauseSilenceMonitorForTyping() {
        silenceMonitor.pauseForTyping(6_000L)
    }

    private fun handleSilenceAction(action: SilenceMonitor.Action) {
        if (!_state.value.active || _state.value.chimeInEnabled) return
        if (!repo.settings.state.value.deadAirPromptEnabled) return
        when (action) {
            SilenceMonitor.Action.NONE -> Unit
            SilenceMonitor.Action.PROMPT_CALLER -> {
                val prompt = "Hello? Are you still there?"
                clearDrainWait()
                commitPendingPartial()
                _state.update {
                    it.copy(
                        phase = ScreeningPhase.SPEAKING,
                        transcript = it.transcript + TranscriptLine(fromCaller = false, text = prompt),
                    )
                }
                replies.speakText(prompt) {
                    markSpeechDone {
                        _state.update { if (it.active) it.copy(phase = ScreeningPhase.LISTENING) else it }
                        if (_state.value.active && !_state.value.chimeInEnabled) silenceMonitor.arm(afterPrompt = true)
                    }
                }
            }
            SilenceMonitor.Action.AUTO_HANGUP -> {
                android.util.Log.i("Triage", "SilenceMonitor: auto-hanging up after dead air")
                hangup()
            }
        }
    }

    fun answerLive() {
        android.util.Log.i("Triage", "answerLive: requesting takeover to live call")
        val rec = beginFinalizeSession()
        bridge.takeoverLiveCall()
        _state.value = ScreeningUiState()
        ScreeningService.stop(app)
        if (rec != null) persistOrDiscardAsync(rec, isTakeover = true)
    }

    fun hangup() {
        val rec = beginFinalizeSession()
        bridge.hangup()
        _state.value = ScreeningUiState()
        ScreeningService.stop(app)
        if (rec != null) persistOrDiscardAsync(rec, isTakeover = false)
    }

    private fun onCallEnded() {
        val rec = beginFinalizeSession()
        _state.value = ScreeningUiState()
        ScreeningService.stop(app)
        if (rec != null) persistOrDiscardAsync(rec, isTakeover = false)
    }

    private fun maybeRefreshDynamicChips() {
        val s = repo.settings.state.value
        val cur = _state.value
        if (!cur.active || cur.liveVoicemailMode) return
        if (!s.cloudIntelligenceEnabled || !s.cloudDynamicChips || !cloudKeyStore.hasKey()) {
            android.util.Log.i(
                "Triage",
                "chips skipped: enabled=${s.cloudIntelligenceEnabled} dyn=${s.cloudDynamicChips} hasKey=${cloudKeyStore.hasKey()}"
            )
            return
        }
        if (s.cloudUnknownOnly && cur.callerName != null) {
            android.util.Log.i("Triage", "chips skipped: cloudUnknownOnly=true and caller is saved contact")
            return
        }
        val transcriptSnap = cur.transcript
        val is1600 = cur.isTrai1600
        val sessionStart = cur.startedAtMs
        chipJob?.cancel()
        chipJob = scope.launch(Dispatchers.IO) {
            val apiKey = cloudKeyStore.get() ?: run {
                android.util.Log.w("Triage", "chips skipped: cloudKeyStore.get() returned null")
                return@launch
            }
            val aiChips = geminiClient.suggestChips(apiKey, transcriptSnap, is1600) ?: return@launch
            val pinnedVoicemail = defaultChips.firstOrNull { it.id == "voicemail" }
                ?: QuickReplyChip(
                    "voicemail",
                    "Take a message",
                    "I can't pick up right now—please leave a message and I'll get back to you.",
                )
            val merged = (aiChips.filterNot { it.label.equals(pinnedVoicemail.label, ignoreCase = true) } + pinnedVoicemail)
            _state.update { st ->
                if (!st.active || st.startedAtMs != sessionStart) st
                else st.copy(chips = merged)
            }
        }
    }

    private data class FinalizeSnapshot(
        val recorder: StereoWaveRecorder,
        val transcript: List<TranscriptLine>,
        val liveVoicemailMode: Boolean,
        val callerNumber: String,
        val callerName: String?,
        val startedAtMs: Long,
        val isTrai1600: Boolean,
        val isOutbound: Boolean,
    )

    private fun stopCloudSockets() {
        pendingHangupJob?.cancel()
        pendingHangupJob = null
        pendingHangupToolId = null
        agentCapJob?.cancel()
        agentCapJob = null
        liveAgentClient?.stop()
        liveAgentClient = null
        liveSttClient?.stop()
        liveSttClient = null
    }

    /** Fast, non-blocking teardown safe to call on Main thread; detaches recorder atomically. */
    private fun beginFinalizeSession(): FinalizeSnapshot? {
        chipJob?.cancel()
        chipJob = null
        stopCloudSockets()
        stopSyntheticRing()
        clearDrainWait()
        silenceMonitor.reset()
        commitPendingPartial(refreshChips = false)
        replies.cancelAndFlush()
        transcriber?.stop()
        transcriber = null

        val rec = recorderRef.getAndSet(null) ?: return null
        val snap = _state.value
        return FinalizeSnapshot(
            recorder = rec,
            transcript = snap.transcript,
            liveVoicemailMode = snap.liveVoicemailMode,
            callerNumber = snap.callerNumber,
            callerName = snap.callerName,
            startedAtMs = if (snap.startedAtMs > 0L) snap.startedAtMs else System.currentTimeMillis(),
            isTrai1600 = snap.isTrai1600,
            isOutbound = snap.isOutbound,
        )
    }

    /** Flush/patch WAV header, rename atomically, write JSON, and refresh Inbox off the Main thread. */
    private fun persistOrDiscardAsync(snap: FinalizeSnapshot, isTakeover: Boolean) {
        scope.launch(Dispatchers.IO) {
            val rec = snap.recorder
            val hasCallerLine = snap.transcript.any { it.fromCaller }
            val shouldSave = if (isTakeover) {
                rec.durationMs >= 2_000L && (hasCallerLine || rec.hasCallerSpeech)
            } else {
                rec.durationMs >= 2_000L && (hasCallerLine || rec.hasCallerSpeech || snap.liveVoicemailMode)
            }

            if (shouldSave) {
                val source = if (startedAsVoicemail) Voicemail.SOURCE_VOICEMAIL else Voicemail.SOURCE_SCREENED
                if (rec.finish(source = source, transcript = snap.transcript)) {
                    repo.refresh()
                    val s = repo.settings.state.value
                    if (!isTakeover && !snap.isOutbound && s.markVoicemailAsMissed && snap.callerNumber.isNotBlank()) {
                        bridge.markCallAsMissed(snap.callerNumber)
                    }
                    if (!isTakeover && !snap.isOutbound && s.syncVoicemailsToCallLog && snap.callerNumber.isNotBlank()) {
                        val wavFile = File(repo.inboxDir, "${rec.id}.wav")
                        val tx = snap.transcript.filter { it.fromCaller }.joinToString(" ") { it.text }.ifBlank { null }
                        dev.afterbeep.data.VoicemailCallLogSync.syncToSystemVoicemail(
                            ctx = app,
                            number = snap.callerNumber,
                            dateMs = snap.startedAtMs,
                            durationSec = (rec.durationMs / 1000L).coerceAtLeast(1L),
                            wavFile = wavFile,
                            transcription = tx,
                        )
                    }
                    val agentSum = agentSummaryOverride
                    val agentCat = agentCategoryOverride ?: "Other"
                    agentSummaryOverride = null
                    agentCategoryOverride = null
                    if (!agentSum.isNullOrBlank()) {
                        repo.patchSummary(rec.id, agentSum.take(90), agentCat)
                    } else if (
                        s.cloudIntelligenceEnabled &&
                        s.cloudInboxSummary &&
                        cloudKeyStore.hasKey() &&
                        hasCallerLine &&
                        (!s.cloudUnknownOnly || snap.callerName == null)
                    ) {
                        val apiKey = cloudKeyStore.get()
                        if (apiKey != null) {
                            val summary = geminiClient.summarizeCall(apiKey, snap.transcript, snap.isTrai1600)
                            if (summary != null) {
                                repo.patchSummary(rec.id, summary.summary, summary.category)
                                android.util.Log.i("Triage", "summary patched for ${rec.id} (${summary.category})")
                            }
                        } else {
                            android.util.Log.w("Triage", "summary skipped: cloudKeyStore.get() returned null")
                        }
                    } else {
                        android.util.Log.i(
                            "Triage",
                            "summary skipped: enabled=${s.cloudIntelligenceEnabled} sum=${s.cloudInboxSummary} hasKey=${cloudKeyStore.hasKey()} hasCaller=$hasCallerLine unknownOnly=${s.cloudUnknownOnly} saved=${snap.callerName != null}"
                        )
                    }
                }
            } else {
                android.util.Log.i(
                    "Triage",
                    "finalizeSession: discarded (takeover=$isTakeover durMs=${rec.durationMs} callerLine=$hasCallerLine speech=${rec.hasCallerSpeech})"
                )
                rec.discard()
            }
        }
    }

    private fun startSyntheticRing(force: Boolean = false) {
        if (!force && isManualSession) {
            android.util.Log.i("Triage", "startSyntheticRing: skipped for manual offer session")
            return
        }
        synchronized(ringLock) {
            if (_state.value.syntheticRinging || !_state.value.active) return
            bridge.setSyntheticRingMode(true)
            val result = runCatching {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                val rt = RingtoneManager.getRingtone(app, uri)
                val boost = repo.settings.state.value.boostSyntheticRing
                rt.audioAttributes = AudioAttributes.Builder()
                    .setUsage(
                        if (boost) AudioAttributes.USAGE_ALARM
                        else AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                rt.isLooping = true
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    rt.volume = 1.0f
                }
                rt.play()
                syntheticRingtone = rt
                runCatching {
                    val vib = app.getSystemService(VibratorManager::class.java)?.defaultVibrator
                    if (vib != null && vib.hasVibrator()) {
                        val pattern = longArrayOf(0, 600, 900)
                        val attrs = VibrationAttributes.Builder()
                            .setUsage(VibrationAttributes.USAGE_RINGTONE)
                            .build()
                        vib.vibrate(VibrationEffect.createWaveform(pattern, 0), attrs)
                        syntheticVibrator = vib
                    }
                }
                _state.update { it.copy(syntheticRinging = true) }
            }
            android.util.Log.i("Triage", "startSyntheticRing: success=${result.isSuccess} err=${result.exceptionOrNull()?.message}")
            if (result.isFailure) {
                bridge.setSyntheticRingMode(false)
            }
        }
    }

    fun stopSyntheticRing() {
        synchronized(ringLock) {
            if (!_state.value.syntheticRinging && syntheticRingtone == null && syntheticVibrator == null) return
            runCatching { syntheticRingtone?.stop() }
            runCatching { syntheticVibrator?.cancel() }
            syntheticRingtone = null
            syntheticVibrator = null
            bridge.setSyntheticRingMode(false)
            _state.update { it.copy(syntheticRinging = false) }
        }
    }

    private fun launchScreeningSheet() {
        runCatching {
            app.startActivity(
                Intent(app, ScreeningActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    }
}
