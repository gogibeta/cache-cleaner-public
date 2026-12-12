package com.cachecleaner.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.cachecleaner.app.MainActivity
import com.cachecleaner.app.R
import com.cachecleaner.app.accessibility.CacheClearEngine
import com.cachecleaner.app.accessibility.CacheClearEngineHolder
import com.cachecleaner.app.accessibility.A11yState
import com.cachecleaner.app.accessibility.CacheAccessService
import com.cachecleaner.app.ui.formatBytes
import com.cachecleaner.app.ui.RunSummary
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that hosts a clean run so the automation survives while
 * the Settings app is in the foreground. Shows live progress in its
 * notification and a summary when done.
 */
class CacheRunnerService : Service() {

    companion object {
        const val ACTION_START = "com.cachecleaner.app.action.START"
        const val ACTION_CANCEL = "com.cachecleaner.app.action.CANCEL"
        const val EXTRA_PACKAGES = "packages"
        const val EXTRA_TURBO = "turbo"

        /** Bounded wait for an enabled-but-not-connected service to bind. */
        private const val CONNECT_WAIT_MS = 5000L

        private const val CHANNEL_ID = "clean_run"
        private const val NOTIF_ID = 1001

        fun start(context: Context, packages: List<String>, turbo: Boolean) {
            val intent = Intent(context, CacheRunnerService::class.java).apply {
                action = ACTION_START
                putStringArrayListExtra(EXTRA_PACKAGES, ArrayList(packages))
                putExtra(EXTRA_TURBO, turbo)
            }
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
            }
        }

        /**
         * Cancels the current run directly instead of startService():
         * while Settings is foreground our app is in the background, where
         * startService() is illegal on Android 12+ and the cancel silently
         * did nothing. Stopping the service triggers onDestroy, which also
         * cancels the engine.
         */
        fun cancel(context: Context) {
            try {
                CacheClearEngineHolder.engine?.cancel()
            } catch (_: Exception) {
            }
            RunProgress.clear()
            try {
                context.stopService(Intent(context, CacheRunnerService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    // Exception handler: nothing may crash the process — Android disables
    // the accessibility service when its app crashes.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main +
            CoroutineExceptionHandler { _, _ -> }
    )
    private var engine: CacheClearEngine? = null

    /**
     * Identifies the run this service instance is hosting. A stale
     * onFinished (cancelled run finishing late, previous service instance)
     * must not clear the new run's progress, press Back, or stopSelf() the
     * service hosting the new run.
     */
    private var currentRunId = 0

    /**
     * Partial wake lock held for the whole run. On vivo/OriginOS the
     * accessibility service was being removed mid-run (user report
     * 2026-12-13: enable, tap Clean, service gone, re-add, works on the
     * third try; Stop Apps with shorter runs was unaffected). Keeping the
     * CPU awake and the process foreground for the full run stops the
     * OEM power manager from killing the process — and with it the
     * bound accessibility service — while Settings is in front.
     */
    private var wakeLock: PowerManager.WakeLock? = null

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "CacheCleaner:cleanRun"
            ).apply {
                setReferenceCounted(false)
                // Bounded: a run is minutes at most; never hold forever.
                acquire(15 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                currentRunId++
                engine?.cancel()
                RunProgress.clear()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val packages =
                    intent.getStringArrayListExtra(EXTRA_PACKAGES)?.toList() ?: emptyList()
                val turbo = intent.getBooleanExtra(EXTRA_TURBO, false)
                if (packages.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (CacheAccessService.state(this) == A11yState.DISABLED) {
                    notifySummary(
                        getString(R.string.notif_accessibility_needed_title),
                        getString(R.string.notif_accessibility_needed_text)
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }
                // ENABLED_NOT_CONNECTED falls through: beginRun waits a
                // bounded time for the bind, then fails gracefully with
                // the re-enable message instead of a silent dead run.
                if (CacheClearEngineHolder.engine?.running == true) {
                    // A run is already in flight: never swap its listener
                    // or queue out from under it.
                    return START_NOT_STICKY
                }
                startAsForeground(getString(R.string.notif_starting))
                acquireWakeLock()
                beginRun(packages, turbo)
            }
        }
        return START_NOT_STICKY
    }

    private fun beginRun(packages: List<String>, turbo: Boolean) {
        val eng = CacheClearEngineHolder.engine
            ?: CacheClearEngine(applicationContext).also { CacheClearEngineHolder.engine = it }
        engine = eng
        val runId = ++currentRunId
        if (CacheAccessService.instance == null) {
            // Enabled in Settings but not bound yet (system killed it, or
            // it is still binding after being toggled on). Wait a bounded
            // time for the bind; if it never comes, fail gracefully with
            // the re-enable message — never a silent hang.
            scope.launch {
                val deadline = System.currentTimeMillis() + CONNECT_WAIT_MS
                while (CacheAccessService.instance == null &&
                    System.currentTimeMillis() < deadline
                ) {
                    if (runId != currentRunId) return@launch
                    kotlinx.coroutines.delay(200)
                }
                if (runId != currentRunId) return@launch
                if (CacheAccessService.instance == null) {
                    RunProgress.clear()
                    RunCompletion.publish(
                        RunSummary(
                            cleaned = 0,
                            failed = packages.distinct().size,
                            skipped = 0,
                            cacheFreedBytes = 0L,
                            durationMs = 0L,
                            turbo = turbo,
                            serviceLost = true
                        )
                    )
                    notifySummary(
                        getString(R.string.notif_service_stopped_title),
                        getString(R.string.notif_service_stopped_text)
                    )
                    engine = null
                    stopSelf()
                    return@launch
                }
                startEngine(eng, runId, packages, turbo)
            }
            return
        }
        startEngine(eng, runId, packages, turbo)
    }

    private fun startEngine(
        eng: CacheClearEngine,
        runId: Int,
        packages: List<String>,
        turbo: Boolean
    ) {
        eng.start(packages, turbo, object : CacheClearEngine.Listener {
            override fun onProgress(done: Int, total: Int, currentPackage: String?) {
                updateProgress(done, total, currentPackage)
            }

            override fun onFinished(result: CacheClearEngine.RunResult) {
                if (runId != currentRunId) {
                    return
                }
                // Run over: drop the progress overlay and hand the UI the
                // structured summary in memory. The UI shows the result
                // card and refreshes the app list exactly once per run
                // (keyed by the publication sequence number).
                RunProgress.clear()
                RunCompletion.publish(
                    RunSummary(
                        cleaned = result.cleaned.size,
                        failed = result.failed.size,
                        skipped = result.skipped.size,
                        cacheFreedBytes = result.cacheFreedBytes,
                        durationMs = result.durationMs,
                        turbo = turbo,
                        serviceLost = result.serviceLost
                    )
                )
                scope.launch {
                    if (result.serviceLost) {
                        notifySummary(
                            getString(R.string.notif_service_stopped_title),
                            getString(R.string.notif_service_stopped_text)
                        )
                    } else {
                        val text = getString(
                            R.string.notif_done_text,
                            result.cleaned.size,
                            result.failed.size,
                            result.skipped.size,
                            formatBytes(result.cacheFreedBytes)
                        )
                        notifySummary(getString(R.string.notif_done_title), text)
                    }
                    // Return the user to the app. After the last OK click we are
                    // sitting on the last App info screen, so without this
                    // the user is left staring at Settings with no success
                    // message. BACK closes the App info screen (it was
                    // opened NO_HISTORY) and reveals our MainActivity; the
                    // explicit launch is a fallback.
                    // Runs in NonCancellable: the service scope can be
                    // cancelled under us (e.g. the system destroying the
                    // service right as the run ends), which used to abort
                    // the return with a JobCancellationException and leave
                    // the user stuck on the Settings screen.
                    try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            kotlinx.coroutines.delay(800) // let the last OK click land
                            // A new run may have started during the delay:
                            // pressing Back / launching MainActivity now
                            // would interrupt its Settings flow.
                            if (runId != currentRunId) return@withContext
                            val svc = CacheAccessService.instance
                            if (svc != null) {
                                svc.pressBack()
                                kotlinx.coroutines.delay(600)
                            }
                            try {
                                val home = Intent(applicationContext, MainActivity::class.java)
                                    .setFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    )
                                startActivity(home)
                            } catch (_: Exception) {
                            }
                        }
                    } catch (_: Exception) {
                    }
                    // Keep the summary visible briefly, then stop — unless
                    // a new run started in the meantime (second run right
                    // after the first): stopping now would kill its service.
                    try {
                        kotlinx.coroutines.delay(4000)
                    } catch (_: Exception) {
                    }
                    if (runId == currentRunId) {
                        engine = null
                        stopSelf()
                    }
                }
            }
        })
    }

    private fun startAsForeground(text: String) {
        val notification = buildNotification(text, null, 0, 0)
        try {
            // FOREGROUND_SERVICE_TYPE_SPECIAL_USE exists only on API 34+;
            // passing its (unknown) type bit on older releases is undefined
            // behavior, so use the untyped overload there.
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            // As a last resort keep the service running without foreground
            // state; the run itself does not depend on it.
        }
    }

    private fun updateProgress(done: Int, total: Int, currentPackage: String?) {
        val label = currentPackage?.let { pkg ->
            try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            } catch (_: Exception) {
                pkg
            }
        }
        // Mirror to the UI overlay.
        RunProgress.update(done, total, label)
        val text = if (label != null) {
            getString(R.string.notif_progress_text, done + 1, total, label)
        } else {
            getString(R.string.notif_finishing)
        }
        notifyProgress(buildNotification(text, label, done, total))
    }

    private fun buildNotification(
        text: String,
        label: String?,
        done: Int,
        total: Int
    ): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Broadcast, not getService: starting a service from the
        // notification while backgrounded is restricted on Android 12+,
        // which made notification Cancel silently do nothing.
        val cancelIntent = PendingIntent.getBroadcast(
            this, 1,
            Intent(this, CancelRunReceiver::class.java).apply {
                action = ACTION_CANCEL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                R.drawable.ic_notification,
                getString(R.string.cancel),
                cancelIntent
            )
        if (total > 0) builder.setProgress(total, done.coerceIn(0, total), false)
        return builder.build()
    }

    private fun notifyProgress(notification: Notification) {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun notifySummary(title: String, text: String) {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        getString(R.string.notif_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = getString(R.string.notif_channel_desc)
                    }
                )
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        try {
            engine?.cancel()
        } catch (_: Exception) {
        }
        RunProgress.clear()
        scope.cancel()
        super.onDestroy()
    }
}

/**
 * Notification Cancel action target. A broadcast receiver (unlike
 * startService) can be delivered while the app is backgrounded behind
 * Settings; it cancels the engine and stops the runner service.
 */
class CancelRunReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        CacheRunnerService.cancel(context)
    }
}
