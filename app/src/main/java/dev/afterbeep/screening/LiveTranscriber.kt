package dev.afterbeep.screening

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import dev.afterbeep.engine.bridge.BridgeProtocol
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pipes raw 16 kHz mono PCM16 downlink audio from the shell bridge into Android 13+'s
 * on-device SpeechRecognizer via EXTRA_AUDIO_SOURCE (ParcelFileDescriptor pipe).
 *
 * Uses a bounded drop-oldest queue + dedicated writer thread so a stalled or restarting
 * SpeechRecognizer can never block BridgeClient's socket read loop.
 */
class LiveTranscriber(
    private val ctx: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onFirstSpeech: () -> Unit,
    private val onCommitPartial: () -> Unit = {},
    private val multilingualEnabled: Boolean = true,
    private val romanizeEnabled: Boolean = true,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val speechSeen = AtomicBoolean(false)
    private val sessionGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val pcmQueue = ArrayBlockingQueue<ByteArray>(64)

    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var pipeRead: ParcelFileDescriptor? = null
    @Volatile private var pipeWrite: ParcelFileDescriptor? = null
    @Volatile private var pipeOut: OutputStream? = null
    @Volatile private var writerThread: Thread? = null
    private var consecutiveErrors = 0
    @Volatile private var fellBackToEnglish = false

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val myGen = sessionGen.incrementAndGet()
        speechSeen.set(false)
        consecutiveErrors = 0
        pcmQueue.clear()
        writerThread = Thread({ pipeWriterLoop(myGen) }, "transcriber-pipe").apply {
            isDaemon = true
            start()
        }
        mainHandler.post { startSessionLocked() }
    }

    /** Non-blocking: called from BridgeClient IO thread for each 20 ms downlink PCM frame. */
    fun feedPcm(pcm: ByteArray) {
        if (!running.get()) return
        while (!pcmQueue.offer(pcm)) {
            pcmQueue.poll()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        sessionGen.incrementAndGet()
        pcmQueue.clear()
        writerThread?.interrupt()
        writerThread = null
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post { teardownSessionLocked() }
    }

    private fun pipeWriterLoop(myGen: Int) {
        while (running.get() && myGen == sessionGen.get()) {
            try {
                val frame = pcmQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (myGen != sessionGen.get()) break
                val out = pipeOut ?: continue
                runCatching { out.write(frame) }
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun startSessionLocked() {
        if (!running.get()) return
        teardownSessionLocked()

        try {
            val pipe = ParcelFileDescriptor.createPipe()
            pipeRead = pipe[0]
            pipeWrite = pipe[1]
            pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])

            val sr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
            ) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            } else {
                SpeechRecognizer.createSpeechRecognizer(ctx)
            }
            recognizer = sr

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    consecutiveErrors = 0
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onPartialResults(partialResults: Bundle?) {
                    val rawText = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    val text = if (romanizeEnabled) IndicTransliterator.romanizeIfIndic(rawText) else rawText
                    if (text.isNotEmpty()) {
                        consecutiveErrors = 0
                        if (text.length >= 2 && speechSeen.compareAndSet(false, true)) onFirstSpeech()
                        onPartial(text)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val rawText = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    val text = if (romanizeEnabled) IndicTransliterator.romanizeIfIndic(rawText) else rawText
                    if (text.isNotEmpty()) {
                        consecutiveErrors = 0
                        if (text.length >= 2 && speechSeen.compareAndSet(false, true)) onFirstSpeech()
                        onFinal(text)
                    }
                    onPartial("")
                    if (running.get()) mainHandler.postDelayed({ startSessionLocked() }, 120)
                }

                override fun onError(error: Int) {
                    if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH) {
                        onCommitPartial()
                    } else {
                        onPartial("")
                    }
                    val langUnavailable = error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                    if (langUnavailable && multilingualEnabled && !fellBackToEnglish &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    ) {
                        fellBackToEnglish = true
                        Log.w(TAG, "Multilingual offline pack unavailable (err=$error) -> falling back to plain en-IN")
                        if (running.get()) mainHandler.postDelayed({ startSessionLocked() }, 150)
                        return
                    }
                    val fatal = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || langUnavailable
                    if (fatal) {
                        Log.w(TAG, "SpeechRecognizer fatal error=$error (check RECORD_AUDIO permission / en-IN pack)")
                        stop()
                        return
                    }
                    Log.d(TAG, "SpeechRecognizer onError=$error")
                    if (!running.get()) return
                    consecutiveErrors++
                    val backoffMs = (250L * consecutiveErrors.coerceAtMost(8))
                    mainHandler.postDelayed({ startSessionLocked() }, backoffMs)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    multilingualEnabled && !fellBackToEnglish
                ) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    putStringArrayListExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                        arrayListOf("en-IN", "hi-IN", "kn-IN", "te-IN"),
                    )
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipeRead)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, BridgeProtocol.SAMPLE_RATE)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                }
            }
            sr.startListening(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to start LiveTranscriber: ${t.message}")
            teardownSessionLocked()
        }
    }

    private fun teardownSessionLocked() {
        runCatching { recognizer?.cancel(); recognizer?.destroy() }
        recognizer = null
        runCatching { pipeOut?.close() }
        pipeOut = null
        runCatching { pipeWrite?.close() }
        pipeWrite = null
        runCatching { pipeRead?.close() }
        pipeRead = null
    }

    companion object {
        private const val TAG = "LiveTranscriber"
    }
}
