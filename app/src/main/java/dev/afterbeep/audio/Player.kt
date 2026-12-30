package dev.afterbeep.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class PlaybackState(
    val key: String? = null,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: Float = 1f,
    val earpiece: Boolean = false,
) {
    val progress: Float get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}

/** Single shared player for messages and greeting previews, with real earpiece/speaker routing. */
class Player(private val ctx: Context? = null) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mp: MediaPlayer? = null
    private var currentFile: File? = null
    private var ticker: Job? = null
    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val audioManager: AudioManager?
        get() = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    fun toggle(key: String, file: File) {
        val s = _state.value
        if (s.key == key && mp != null) {
            if (s.playing) pause() else resume()
            return
        }
        startFresh(key, file, startAtMs = 0, earpiece = s.earpiece, speed = s.speed)
    }

    private fun startFresh(key: String, file: File, startAtMs: Long, earpiece: Boolean, speed: Float) {
        releaseInternal(keepEarpiecePref = true)
        currentFile = file
        applyAudioRoute(earpiece)
        val usage = if (earpiece) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
        val p = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            setDataSource(file.absolutePath)
            prepare()
            if (startAtMs > 0L) seekTo(startAtMs.toInt())
            setOnCompletionListener {
                _state.value = _state.value.copy(playing = false, positionMs = _state.value.durationMs)
                stopTicker()
                clearAudioRoute()
            }
        }
        mp = p
        _state.value = PlaybackState(key, false, startAtMs, p.duration.toLong(), speed, earpiece)
        resume()
    }

    fun toggleEarpiece() {
        val s = _state.value
        val next = !s.earpiece
        _state.value = s.copy(earpiece = next)
        val file = currentFile
        val key = s.key
        if (key != null && file != null && mp != null && s.playing) {
            startFresh(key, file, startAtMs = s.positionMs, earpiece = next, speed = s.speed)
        } else if (!next) {
            clearAudioRoute()
        }
    }

    fun seek(fraction: Float) {
        val p = mp ?: return
        val pos = (fraction * p.duration).toInt()
        p.seekTo(pos)
        _state.value = _state.value.copy(positionMs = pos.toLong())
    }

    fun cycleSpeed() {
        val next = when (_state.value.speed) { 1f -> 1.5f; 1.5f -> 2f; else -> 1f }
        _state.value = _state.value.copy(speed = next)
        mp?.let { if (it.isPlaying) it.playbackParams = PlaybackParams().setSpeed(next) }
    }

    private fun applyAudioRoute(earpiece: Boolean) {
        val am = audioManager ?: return
        runCatching {
            if (earpiece) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val dev = am.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                    if (dev != null) am.setCommunicationDevice(dev)
                }
            } else {
                clearAudioRoute()
            }
        }
    }

    private fun clearAudioRoute() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            }
            if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    private fun resume() {
        val p = mp ?: return
        if (_state.value.earpiece) applyAudioRoute(true)
        if (_state.value.positionMs >= _state.value.durationMs - 50) p.seekTo(0)
        p.playbackParams = PlaybackParams().setSpeed(_state.value.speed)
        p.start()
        _state.value = _state.value.copy(playing = true)
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                mp?.let { _state.value = _state.value.copy(positionMs = it.currentPosition.toLong()) }
                delay(50)
            }
        }
    }

    fun pause() {
        mp?.pause()
        _state.value = _state.value.copy(playing = false)
        stopTicker()
        clearAudioRoute()
    }

    private fun stopTicker() { ticker?.cancel(); ticker = null }

    private fun releaseInternal(keepEarpiecePref: Boolean) {
        stopTicker()
        mp?.release()
        mp = null
        clearAudioRoute()
        val prev = _state.value
        _state.value = PlaybackState(
            speed = prev.speed,
            earpiece = if (keepEarpiecePref) prev.earpiece else false,
        )
    }

    fun release() {
        currentFile = null
        releaseInternal(keepEarpiecePref = false)
    }
}
