package dev.afterbeep.data

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.VoicemailContract
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Optional helper that mirrors saved Triage voicemails into Android's VoicemailContract provider
 * (`content://com.android.voicemail/voicemail?source_package=<pkg>`).
 *
 * Requires the regular runtime `ADD_VOICEMAIL` permission (no root or default dialer role needed).
 * Best experienced with Google Phone dialer, which renders third-party entries in its Voicemail tab.
 */
object VoicemailCallLogSync {
    private const val TAG = "Triage"

    fun syncToSystemVoicemail(
        ctx: Context,
        number: String,
        dateMs: Long,
        durationSec: Long,
        wavFile: File?,
        transcription: String?,
    ): Boolean {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ADD_VOICEMAIL)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "VoicemailContract sync skipped: ADD_VOICEMAIL permission not granted")
            return false
        }
        return runCatching {
            val cr = ctx.contentResolver
            val sourceUri = VoicemailContract.Voicemails.buildSourceUri(ctx.packageName)
            val hasAudio = wavFile != null && wavFile.exists() && wavFile.length() > 44L
            val values = ContentValues().apply {
                put(VoicemailContract.Voicemails.NUMBER, number)
                put(VoicemailContract.Voicemails.DATE, dateMs)
                put(VoicemailContract.Voicemails.DURATION, durationSec.coerceAtLeast(1L))
                put(VoicemailContract.Voicemails.IS_READ, 0)
                put(VoicemailContract.Voicemails.SOURCE_PACKAGE, ctx.packageName)
                put(VoicemailContract.Voicemails.HAS_CONTENT, if (hasAudio) 1 else 0)
                if (hasAudio) {
                    put(VoicemailContract.Voicemails.MIME_TYPE, "audio/wav")
                }
                if (!transcription.isNullOrBlank()) {
                    put(VoicemailContract.Voicemails.TRANSCRIPTION, transcription.take(1000))
                }
            }
            val inserted = cr.insert(sourceUri, values) ?: return@runCatching false
            if (hasAudio && wavFile != null) {
                cr.openOutputStream(inserted)?.use { out ->
                    wavFile.inputStream().use { inp -> inp.copyTo(out) }
                }
            }
            Log.i(TAG, "VoicemailContract synced: $inserted (audio=$hasAudio)")
            true
        }.onFailure {
            Log.w(TAG, "VoicemailContract sync failed: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }
}
