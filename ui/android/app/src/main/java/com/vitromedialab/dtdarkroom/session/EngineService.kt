package com.vitromedialab.dtdarkroom.session

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vitromedialab.dtdarkroom.AppInfo
import com.vitromedialab.dtdarkroom.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Foreground service that exists only while an export runs: its notification IS the export
 * progress (with cancel when the engine can). When the export ends it leaves the foreground,
 * posts the completion (or failure) notification and stops. No notification at any other time.
 * Without the notification permission it still runs; Android just does not show it.
 *
 * Foreground service type: mediaProcessing on Android 15+ (API 35, the type made for
 * transcoding/rendering media files), dataSync on Android 10 to 14. Both are declared in the
 * manifest with their permissions. Both have a 6 hour budget on Android 15+: onTimeout cancels
 * the export and stops the service so the system never has to.
 */
class EngineService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastPct = -2
    private var doneCount = 0
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        channels(this)
        running.value = true
        goForeground(ExportManager.state.value)
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(60_000)
                val ex = ExportManager.state.value
                if (ex is ExportState.Running) goForeground(ex, force = true)
            }
        }
        scope.launch {
            ExportManager.state.collect { ex ->
                if (ex is ExportState.Running) { goForeground(ex); return@collect }
                // finished (or nothing to do): leave the foreground first, then the result, then stop
                ServiceCompat.stopForeground(this@EngineService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                foreground = false
                clearProgress()
                if (ex !== posted) { posted = ex; result(ex) }
                stopSelf()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_EXPORT) ExportManager.cancel()
        // every startForegroundService() needs a startForeground()
        goForeground(ExportManager.state.value)
        if (ExportManager.state.value !is ExportState.Running) stopSelf()
        return START_NOT_STICKY
    }

    /** Android 15+: the type's time budget ran out (6 h). Stop now, never crash. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service timeout (type $fgsType)")
        ExportManager.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foreground = false
        clearProgress()
        stopSelf()
    }

    override fun onDestroy() {
        running.value = false
        scope.cancel()
        if (ExportManager.state.value !is ExportState.Running) clearProgress()
        super.onDestroy()
    }

    /** startForeground with the progress notification; later calls only update it */
    private fun goForeground(s: ExportState, force: Boolean = false) {
        val n = progress(s as? ExportState.Running, force) ?: return
        if (foreground) { notify(ID_EXPORT, n); return }
        try {
            // Android 15+ gives each type its own daily time budget: when the first is refused, the
            // second may still be allowed
            try { ServiceCompat.startForeground(this, ID_EXPORT, n, fgsType()) }
            catch (t: Throwable) {
                Log.w(TAG, "startForeground (first type): ${t.message ?: t}")
                ServiceCompat.startForeground(this, ID_EXPORT, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
            foreground = true
            lastError = null
        } catch (t: Throwable) {
            // e.g. ForegroundServiceStartNotAllowedException: the export still runs, just unprotected.
            // The progress is shown anyway, as an ordinary notification.
            lastError = t.message ?: t.toString()
            Log.w(TAG, "startForeground: $lastError")
            runCatching { notify(ID_EXPORT, n) }
        }
    }

    // ------------------------------------------------------------------ notifications

    private fun openApp(): PendingIntent? = packageManager.getLaunchIntentForPackage(packageName)?.let {
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** progress notification, or null when unchanged (or the state is not Running and nothing was shown) */
    private fun progress(s: ExportState.Running?, force: Boolean = false): Notification? {
        val r = s ?: ExportState.Running("export", -1f, false)
        val pct = if (r.progress < 0) -1 else (r.progress * 100).roundToInt()
        if (foreground && pct == lastPct && !r.cancelling && !force) return null
        lastPct = pct
        // Its own channel, and not marked silent: Android files silent notifications in a collapsed
        // section at the bottom of the shade and (a common setting) keeps their icon off the status
        // bar, which made the progress look missing. The channel has no sound or vibration instead.
        val b = NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_darkroom)
            .setSubText(AppInfo.NAME)
            .setContentTitle(if (r.cancelling) "stopping export: ${r.name}" else "exporting ${r.name}")
            .setContentText(if (pct >= 0) "$pct%" else "working")
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
            .setOngoing(true).setOnlyAlertOnce(true)
            // If Android ends the app in the middle of an export, nothing is left to take this
            // away: it removes itself unless it is renewed (every minute while the export runs).
            .setTimeoutAfter(PROGRESS_TIMEOUT_MS)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp())
        if (r.canCancel && !r.cancelling) b.addAction(0, "stop", PendingIntent.getService(this, 1,
            Intent(this, EngineService::class.java).setAction(ACTION_CANCEL_EXPORT), PendingIntent.FLAG_IMMUTABLE))
        return b.build()
    }

    private fun result(s: ExportState) {
        when (s) {
            is ExportState.Done -> {
                val view = Intent(Intent.ACTION_VIEW).setDataAndType(s.uri, s.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                val pi = PendingIntent.getActivity(this, 100 + doneCount, view,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                notify(ID_DONE + (doneCount++ % 50), NotificationCompat.Builder(this, CH_EXPORT)
                    .setSmallIcon(R.drawable.ic_stat_darkroom)
                    .setContentTitle("exported ${s.name}")
                    .setContentText("${s.where}  ${s.width}x${s.height}, ${s.millis / 1000} s")
                    .setContentIntent(pi).addAction(0, "open", pi).setAutoCancel(true)
                    .build())
            }
            is ExportState.Failed -> notify(ID_FAILED, NotificationCompat.Builder(this, CH_EXPORT)
                .setSmallIcon(R.drawable.ic_stat_darkroom)
                .setContentTitle(s.message).setContentText(s.name)
                .setContentIntent(openApp()).setAutoCancel(true)
                .build())
            else -> Unit
        }
    }

    private fun nm() = getSystemService(NotificationManager::class.java)

    /** The progress notification must never outlive the export. Leaving the foreground removes it
     *  only when it was posted by startForeground: when that was refused it is an ordinary
     *  notification, and it stays until it is cancelled by id. */
    private fun clearProgress() { runCatching { nm().cancel(ID_EXPORT) } }

    private fun notify(id: Int, n: Notification) {
        if (canPost(this)) nm().notify(id, n)
    }

    companion object {
        private const val TAG = "dt-service"
        const val ACTION_CANCEL_EXPORT = "com.vitromedialab.dtdarkroom.CANCEL_EXPORT"
        private const val CH_EXPORT = "export"
        private const val CH_PROGRESS = "export_progress"
        private const val ID_EXPORT = 2
        private const val PROGRESS_TIMEOUT_MS = 3 * 60_000L

        /** App start: a progress notification from a run of the app that Android ended. */
        fun clearStale(ctx: Context) {
            if (ExportManager.running) return
            runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(ID_EXPORT) }
        }
        private const val ID_FAILED = 3
        private const val ID_DONE = 100

        /** last result notified, so a restarted service does not post it twice */
        private var posted: ExportState? = null
        /** for diagnostics */
        val running = MutableStateFlow(false)
        @Volatile var lastError: String? = null
            private set

        /** Called when an export starts. Never throws. */
        fun ensure(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, EngineService::class.java))
            } catch (t: Throwable) {
                lastError = t.message ?: t.toString()
                Log.w(TAG, "start: $lastError")
            }
        }

        /** mediaProcessing on API 35+, dataSync on 29..34 (mediaProcessing does not exist there) */
        fun fgsType(): Int =
            if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

        fun canPost(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        fun channels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.deleteNotificationChannel("session")   // 0.3.0/0.3.1 had a constant session notification
            nm.createNotificationChannel(NotificationChannel(CH_EXPORT, "Finished exports", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "${AppInfo.NAME}: finished and failed exports" })
            nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Export progress", NotificationManager.IMPORTANCE_DEFAULT)
                .apply {
                    description = "${AppInfo.NAME}: progress of a running export, with a stop button"
                    setSound(null, null); enableVibration(false); setShowBadge(false)
                })
        }
    }
}
