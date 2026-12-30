package dev.afterbeep.engine.bridge

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Binder
import android.os.IBinder
import org.json.JSONObject
import java.io.File

/**
 * Isolates OEM-specific Audio HAL routing and IAudioService reflection calls.
 */
interface AudioRouter {
    fun findTelephonyTxDevice(): AudioDeviceInfo?
    fun enterScreeningMode(silenceLocal: Boolean): SavedAudioState
    fun setLocalRxMuted(muted: Boolean, saved: SavedAudioState)
    /** Temporarily mute/unmute physical mic during screening (e.g. "Chime in"). */
    fun setMicMuted(muted: Boolean)
    /**
     * Releases global RX device mute so the app can play a synthetic ringtone on the speaker,
     * while keeping cellular voice-call downlink muted so the caller stays silent.
     */
    fun setSyntheticRingMode(enabled: Boolean, saved: SavedAudioState)
    /** Restores normal earpiece/Bluetooth + mic routing while keeping the active call alive. */
    fun takeoverToLiveCall(saved: SavedAudioState)
    /** Full teardown after endCall() or caller hangup. */
    fun restoreAfterHangup(saved: SavedAudioState?)
    /** Comfort-noise keepalive amplitude in LSB (0 = digital silence, 4 ≈ -78 dBFS, 64 ≈ -54 dBFS). */
    fun comfortNoiseLsb(): Int = 4
}

data class SavedAudioState(
    val origVoiceVolume: Int?,
    val silencedLocal: Boolean,
)

class OnePlusQualcommAudioRouter(
    private val audioService: Any,
    private val log: (String) -> Unit,
    private val configFile: File? = null,
) : AudioRouter {

    private val modeToken = Binder()
    @Volatile private var micMutedRequested = true
    @Volatile private var rxMutedRequested = true

    companion object {
        private const val PKG_SHELL = "com.android.shell"
        private const val MODE_NORMAL = 0
        private const val MODE_IN_CALL = 2
        private const val MODE_CALL_SCREENING = 4
        private const val STREAM_VOICE_CALL = 0
        private const val ADJUST_MUTE = -100
        private const val ADJUST_UNMUTE = 100

        private val VC_DOWNLINK_MUTE_ON = arrayOf(
            "OPLUS_VC_DOWNLINK_MUTE_MODE=enable",
            "voice_translation_rx_mute=true",
        )
        private val VC_DOWNLINK_MUTE_OFF = arrayOf(
            "OPLUS_VC_DOWNLINK_MUTE_MODE=disable",
            "voice_translation_rx_mute=false",
        )
        private const val DEVICE_RX_MUTE_ON = "device_mute=true;direction=rx"
        private const val DEVICE_RX_MUTE_OFF = "device_mute=false;direction=rx"
    }

    override fun findTelephonyTxDevice(): AudioDeviceInfo? = runCatching {
        val m = AudioManager::class.java.getDeclaredMethod("getDevicesStatic", Int::class.javaPrimitiveType)
        m.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (m.invoke(null, AudioManager.GET_DEVICES_OUTPUTS) as Array<AudioDeviceInfo>)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    }.onFailure { log("getDevicesStatic failed: $it") }.getOrNull()

    override fun enterScreeningMode(silenceLocal: Boolean): SavedAudioState {
        val cfg = readConfig()
        val effectiveSilence = cfg?.takeIf { it.has("silenceLocal") }
            ?.optBoolean("silenceLocal", silenceLocal) ?: silenceLocal
        val muteMic = cfg?.optBoolean("muteMicInScreening", true) ?: true
        val useCallScreeningMode = cfg?.optBoolean("useCallScreeningMode", true) ?: true
        val targetMode = if (useCallScreeningMode) MODE_CALL_SCREENING else MODE_IN_CALL
        micMutedRequested = muteMic
        rxMutedRequested = effectiveSilence
        callAudio("setMicrophoneMute", muteMic)
        callAudio("setMode", targetMode)
        log("enterScreeningMode: silenceLocal=$effectiveSilence (arg=$silenceLocal) muteMic=$muteMic targetMode=$targetMode")
        Thread.sleep(180) // let HAL routing settle
        var origVol: Int? = null
        if (effectiveSilence) {
            origVol = callAudio("getStreamVolume", STREAM_VOICE_CALL) as? Int
            callAudio("setStreamVolume", STREAM_VOICE_CALL, 0, 0)
            callAudio("adjustStreamVolume", STREAM_VOICE_CALL, ADJUST_MUTE, 0)
            VC_DOWNLINK_MUTE_ON.forEach(::setAudioParam)
            setAudioParam(DEVICE_RX_MUTE_ON)
        }
        return SavedAudioState(origVol, effectiveSilence)
    }

    private fun readConfig(): JSONObject? = runCatching {
        val f = configFile ?: return null
        if (!f.exists()) return null
        JSONObject(f.readText(Charsets.UTF_8))
    }.getOrNull()

    override fun setLocalRxMuted(muted: Boolean, saved: SavedAudioState) {
        rxMutedRequested = muted
        if (muted) {
            callAudio("setStreamVolume", STREAM_VOICE_CALL, 0, 0)
            callAudio("adjustStreamVolume", STREAM_VOICE_CALL, ADJUST_MUTE, 0)
            VC_DOWNLINK_MUTE_ON.forEach(::setAudioParam)
            setAudioParam(DEVICE_RX_MUTE_ON)
            val useCallScreeningMode = readConfig()?.optBoolean("useCallScreeningMode", true) ?: true
            // Keep MODE_IN_CALL while Chime-in is active so ColorOS 17 doesn't gate the physical mic
            if (useCallScreeningMode && micMutedRequested) callAudio("setMode", MODE_CALL_SCREENING)
        } else {
            // ColorOS 17 keeps the earpiece silent in MODE_CALL_SCREENING even with RX unmuted;
            // switch to MODE_IN_CALL and re-assert requested mic mute (some OEM HALs clear it on mode change).
            callAudio("setMode", MODE_IN_CALL)
            callAudio("setMicrophoneMute", micMutedRequested)
            setAudioParam(DEVICE_RX_MUTE_OFF)
            VC_DOWNLINK_MUTE_OFF.forEach(::setAudioParam)
            callAudio("adjustStreamVolume", STREAM_VOICE_CALL, ADJUST_UNMUTE, 0)
            saved.origVoiceVolume?.let { callAudio("setStreamVolume", STREAM_VOICE_CALL, it, 0) }
        }
        log("setLocalRxMuted: muted=$muted")
    }

    override fun setMicMuted(muted: Boolean) {
        micMutedRequested = muted
        if (!muted) {
            // ColorOS 17 blocks physical mic uplink in MODE_CALL_SCREENING; switch to MODE_IN_CALL
            // so Chime-in transmits live without ending the screening session.
            callAudio("setMode", MODE_IN_CALL)
            callAudio("setMicrophoneMute", false)
        } else {
            callAudio("setMicrophoneMute", true)
            val useCallScreeningMode = readConfig()?.optBoolean("useCallScreeningMode", true) ?: true
            if (useCallScreeningMode && rxMutedRequested) callAudio("setMode", MODE_CALL_SCREENING)
        }
        log("setMicMuted: muted=$muted mode=${callAudio("getMode")} micMuted=${callAudio("isMicrophoneMuted")}")
    }

    override fun comfortNoiseLsb(): Int =
        (readConfig()?.optInt("comfortNoiseLsb", 4) ?: 4).coerceIn(0, 64)

    override fun setSyntheticRingMode(enabled: Boolean, saved: SavedAudioState) {
        if (enabled) {
            // Drop global RX device mute so STREAM_RING plays on speaker,
            // while keeping VC downlink + voice stream muted so the caller stays silent.
            setAudioParam(DEVICE_RX_MUTE_OFF)
            VC_DOWNLINK_MUTE_ON.forEach(::setAudioParam)
        } else if (saved.silencedLocal) {
            setAudioParam(DEVICE_RX_MUTE_ON)
        }
    }

    override fun takeoverToLiveCall(saved: SavedAudioState) {
        runCatching {
            // Transition back to MODE_IN_CALL first so active cellular audio stays routed
            callAudio("setMode", MODE_IN_CALL)
            setLocalRxMuted(false, saved)
            callAudio("setMicrophoneMute", false)
        }.onFailure { log("takeoverToLiveCall failed: $it") }
    }

    override fun restoreAfterHangup(saved: SavedAudioState?) {
        runCatching {
            setAudioParam(DEVICE_RX_MUTE_OFF)
            VC_DOWNLINK_MUTE_OFF.forEach(::setAudioParam)
            callAudio("adjustStreamVolume", STREAM_VOICE_CALL, ADJUST_UNMUTE, 0)
            saved?.origVoiceVolume?.let { callAudio("setStreamVolume", STREAM_VOICE_CALL, it, 0) }
            callAudio("setMode", MODE_NORMAL)
            micMutedRequested = false
            callAudio("setMicrophoneMute", false)
        }.onFailure { log("restoreAfterHangup failed: $it") }
    }

    private fun setAudioParam(kv: String) {
        runCatching {
            Class.forName("android.media.AudioSystem")
                .getMethod("setParameters", String::class.java)
                .invoke(null, kv)
        }.onFailure { log("setParameters($kv) failed: $it") }
    }

    private fun callAudio(name: String, vararg vals: Any): Any? {
        for (m in audioService.javaClass.methods) {
            if (m.name != name) continue
            val params = m.parameterTypes
            val args = arrayOfNulls<Any>(params.size)
            var vi = 0
            var firstString = true
            var ok = true
            for (i in params.indices) {
                args[i] = when {
                    params[i] == Int::class.javaPrimitiveType ->
                        if (vi < vals.size && vals[vi] is Int) vals[vi++] else 0
                    params[i] == Boolean::class.javaPrimitiveType ->
                        if (vi < vals.size && vals[vi] is Boolean) vals[vi++] else false
                    params[i] == String::class.java ->
                        if (firstString) { firstString = false; PKG_SHELL } else null
                    IBinder::class.java.isAssignableFrom(params[i]) -> modeToken
                    else -> { ok = false; null }
                }
            }
            if (!ok || vi < vals.size) continue
            return runCatching { m.invoke(audioService, *args) }
                .onFailure { log("callAudio($name) failed: $it") }
                .getOrNull()
        }
        return null
    }
}
