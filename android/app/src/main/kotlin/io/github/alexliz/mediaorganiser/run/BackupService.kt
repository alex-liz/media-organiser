package io.github.alexliz.mediaorganiser.run

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import io.github.alexliz.mediaorganiser.MainActivity
import io.github.alexliz.mediaorganiser.MediaOrganiserApp
import io.github.alexliz.mediaorganiser.R
import io.github.alexliz.mediaorganiser.core.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/** Keeps the app running while [RunController] works. It holds no state of its own and never restarts work. */
class BackupService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller get() = (application as MediaOrganiserApp).controller
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private lateinit var wakeLock: PowerManager.WakeLock
    private var lastStartId = 0
    private var observing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "media-organiser:backup")
            .apply { setReferenceCounted(false) }
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) controller.cancel()
        val allowed = try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(controller.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            true
        } catch (_: RuntimeException) {
            // Android 12+ throws an IllegalStateException or SecurityException when it does not allow this.
            false
        }
        if (allowed && controller.state.value.isWorking) wakeLock.acquire(6.hours.inWholeMilliseconds)
        controller.onForeground(allowed)
        if (!observing) {
            observing = true
            scope.launch { observe() }
        } else if (!controller.state.value.isWorking) {
            finish()
        }
        return START_NOT_STICKY
    }

    private suspend fun observe() = controller.state.collectLatest { state ->
        if (!state.isWorking) {
            finish()
            return@collectLatest
        }
        val wait = lastNotified + UPDATE_MILLIS - System.currentTimeMillis()
        if (wait > 0) delay(wait.coerceAtMost(UPDATE_MILLIS).milliseconds)
        lastNotified = System.currentTimeMillis()
        notifications.notify(NOTIFICATION_ID, notification(state))
    }

    private var lastNotified = 0L

    private fun finish() {
        if (wakeLock.isHeld) wakeLock.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        controller.cancel(StopReason.TIME_LIMIT)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun notification(state: RunState): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, BackupService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.cancel), cancel)
        when (state) {
            is RunState.Copying -> {
                builder.setContentTitle(getString(R.string.copying_title))
                    .setContentText(getString(R.string.files_of, state.done, state.total))
                    .setProgress(PERCENT, percent(state.bytesDone, state.bytesTotal), false)
            }
            is RunState.Checking -> {
                builder.setContentTitle(getString(R.string.checking_title))
                    .setProgress(PERCENT, percent(state.bytesDone, state.bytesTotal), state.bytesTotal == 0L)
            }
            else -> builder.setContentTitle(getString(R.string.scanning_title)).setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun percent(done: Long, total: Long) = if (total <= 0) 0 else (done * PERCENT / total).toInt()

    companion object {
        private const val CHANNEL = "backup"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_CANCEL = "cancel"
        private const val UPDATE_MILLIS = 500L
        private const val PERCENT = 100

        /** False if Android refuses. */
        fun start(context: Context): Boolean =
            try {
                context.startForegroundService(Intent(context, BackupService::class.java)) != null
            } catch (_: RuntimeException) {
                false
            }
    }
}
