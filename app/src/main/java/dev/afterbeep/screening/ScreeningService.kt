package dev.afterbeep.screening

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import dev.afterbeep.AfterbeepApp
import dev.afterbeep.R
import dev.afterbeep.ui.ScreeningActivity
import dev.afterbeep.ui.ScreeningOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Active-call-only foreground service (zero idle overhead) that posts either:
 *  - A Pixel-style "Screen call" heads-up offer while the phone rings normally (RINGING_OFFER), or
 *  - The interactive Live Screening notification with Answer Live, Listen In, and Hang Up controls.
 */
class ScreeningService : Service() {

    private val overlayScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlay: ScreeningOverlay? = null

    override fun onCreate() {
        super.onCreate()
        val coord = AfterbeepApp.instance.screening
        val ov = ScreeningOverlay(this, coord)
        overlay = ov
        overlayScope.launch {
            coord.state.collect { st -> ov.update(st) }
        }
    }

    override fun onDestroy() {
        overlayScope.cancel()
        overlay?.destroy()
        overlay = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val coord = AfterbeepApp.instance.screening
        when (intent?.action) {
            ACTION_START_SCREENING -> {
                coord.acceptManualScreening()
                return START_NOT_STICKY
            }
            ACTION_ANSWER_LIVE -> {
                coord.answerLive()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PEEK -> {
                coord.toggleEarPeek()
                return START_NOT_STICKY
            }
            ACTION_HANGUP -> {
                coord.hangup()
                return START_NOT_STICKY
            }
        }

        val cur = coord.state.value
        val notif = buildNotification(this, cur)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        if (!cur.active) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    companion object {
        const val NOTIF_ID = 42
        const val ACTION_START_SCREENING = "dev.afterbeep.SCREEN_START"
        const val ACTION_ANSWER_LIVE = "dev.afterbeep.SCREEN_ANSWER_LIVE"
        const val ACTION_TOGGLE_PEEK = "dev.afterbeep.SCREEN_TOGGLE_PEEK"
        const val ACTION_HANGUP = "dev.afterbeep.SCREEN_HANGUP"

        fun start(ctx: Context) {
            runCatching {
                ctx.startForegroundService(Intent(ctx, ScreeningService::class.java))
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, ScreeningService::class.java)) }
            ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        }

        fun updateNotification(ctx: Context) {
            val state = AfterbeepApp.instance.screening.state.value
            if (!state.active) return
            ctx.getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(ctx, state))
        }

        fun buildNotification(ctx: Context, s: ScreeningUiState): Notification {
            val hasOverlay = Settings.canDrawOverlays(ctx)
            if (s.phase == ScreeningPhase.RINGING_OFFER) {
                val screenPi = if (hasOverlay) {
                    serviceAction(ctx, 104, ACTION_START_SCREENING)
                } else {
                    // Use PendingIntent.getActivity fallback when overlay permission isn't granted (exempt from Android 14+ BAL)
                    PendingIntent.getActivity(
                        ctx, 104,
                        Intent(ctx, ScreeningActivity::class.java)
                            .putExtra(ScreeningActivity.EXTRA_START_MANUAL_SCREENING, true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                }
                val title = buildString {
                    append("Incoming · ")
                    append(s.displayName)
                    if (s.isTrai1600) append(" (Bank/Service)")
                }
                return NotificationCompat.Builder(ctx, AfterbeepApp.CH_SCREENING)
                    .setSmallIcon(R.drawable.ic_stat_beep)
                    .setColor(0xFFFF8A4C.toInt())
                    .setContentTitle(title)
                    .setContentText("Tap Screen call to let Afterbeep ask who's calling")
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(screenPi)
                    .addAction(R.drawable.ic_stat_beep, "Screen call", screenPi)
                    .build()
            }

            val openIntent = PendingIntent.getActivity(
                ctx, 100,
                Intent(ctx, ScreeningActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val answerPi = serviceAction(ctx, 101, ACTION_ANSWER_LIVE)
            val peekPi = serviceAction(ctx, 102, ACTION_TOGGLE_PEEK)
            val hangupPi = serviceAction(ctx, 103, ACTION_HANGUP)

            val latestLine = s.partialText.ifBlank {
                s.transcript.lastOrNull { it.fromCaller }?.text
                    ?: when (s.phase) {
                        ScreeningPhase.GREETING -> "Playing screening opener…"
                        ScreeningPhase.SPEAKING -> "Speaking reply…"
                        else -> "Screening call silently…"
                    }
            }
            val title = buildString {
                append("Screening · ")
                append(s.displayName)
                if (s.isTrai1600) append(" (Bank/Service)")
            }

            val builder = NotificationCompat.Builder(ctx, AfterbeepApp.CH_SCREENING)
                .setSmallIcon(R.drawable.ic_stat_beep)
                .setColor(0xFFFF8A4C.toInt())
                .setContentTitle(title)
                .setContentText(latestLine)
                .setStyle(NotificationCompat.BigTextStyle().bigText(latestLine))
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openIntent)
                .addAction(R.drawable.ic_stat_beep, "Answer Live", answerPi)
                .addAction(R.drawable.ic_stat_beep, if (s.earPeekEnabled) "Mute Ear" else "Listen In", peekPi)
                .addAction(R.drawable.ic_stat_beep, "Hang Up", hangupPi)
            if (!hasOverlay) {
                builder.setFullScreenIntent(openIntent, true)
            }
            return builder.build()
        }

        private fun serviceAction(ctx: Context, code: Int, action: String): PendingIntent =
            PendingIntent.getService(
                ctx, code,
                Intent(ctx, ScreeningService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}
