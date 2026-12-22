package com.efira.app.anatel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.efira.app.EfiraApp
import com.efira.app.MainActivity
import com.efira.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentSkipListSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground service (`dataSync`) that downloads and processes Anatel Licenciamento
 * state ZIP/CSV files without getting interrupted when the user switches apps or turns off the screen.
 */
class AnatelSyncService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancelled = AtomicBoolean(false)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var syncStartMs: Long = 0L

    private val store: AnatelStore
        get() = (application as EfiraApp).services.anatel

    private val notifications: NotificationManager
        get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelled.set(true)
            job?.cancel()
            store.updateSyncProgress(AnatelSyncProgress(running = false, cancelled = true, phase = "Cancelled"))
            stopSelf()
            return START_NOT_STICKY
        }

        val ufs = intent?.getStringArrayListExtra(EXTRA_UFS)?.filter { it.length == 2 }?.distinct().orEmpty()
        if (ufs.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (job?.isActive == true) {
            // Already running a sync job.
            return START_NOT_STICKY
        }

        cancelled.set(false)
        syncStartMs = System.currentTimeMillis()
        val initial = AnatelSyncProgress(
            running = true,
            ufsTotal = ufs.size,
            ufsDone = 0,
            currentUf = ufs.first(),
            phase = "Starting Anatel sync…",
        )
        store.updateSyncProgress(initial)
        startForegroundCompat(buildNotification(initial))
        acquireWakeLock()

        job = serviceScope.launch {
            val downloader = AnatelDownloader(applicationContext)
            val done = AtomicInteger(0)
            val downloadedCount = AtomicInteger(0)
            val processingUfs = ConcurrentSkipListSet<String>()
            val lastNotifyMs = AtomicLong(0L)
            val activeDownloadUf = AtomicReference<String?>(null)
            val activeDownloadBytes = AtomicLong(0L)
            val activeDownloadTotal = AtomicLong(-1L)
            val activeDownloadPhase = AtomicReference("Starting…")

            fun emitProgress(force: Boolean = false) {
                val now = System.currentTimeMillis()
                if (!force && now - lastNotifyMs.get() < 250L) return
                lastNotifyMs.set(now)

                val dlUf = activeDownloadUf.get()
                val dlBytes = activeDownloadBytes.get()
                val dlTotal = activeDownloadTotal.get()
                val dlPhase = activeDownloadPhase.get()
                val procList = processingUfs.toList()
                val dlPart = when {
                    dlUf != null && dlTotal > 0L -> {
                        val mb = dlBytes / (1024.0 * 1024.0)
                        val tot = dlTotal / (1024.0 * 1024.0)
                        String.format("↓ %s %.1f/%.1f MB", dlUf, mb, tot)
                    }
                    dlUf != null -> "↓ $dlUf ($dlPhase)"
                    else -> null
                }
                val procPart = when {
                    procList.isEmpty() -> null
                    procList.size <= 3 -> "⚙ ${procList.joinToString(", ")}"
                    else -> "⚙ ${procList.take(3).joinToString(", ")} +${procList.size - 3}"
                }
                val queued = (downloadedCount.get() - done.get() - procList.size).coerceAtLeast(0)
                val queuePart = if (queued > 0) "($queued queued)" else null
                val combinedPhase = listOfNotNull(dlPart, procPart, queuePart).joinToString(" · ")
                    .ifEmpty { "Syncing…" }

                val progress = AnatelSyncProgress(
                    running = true,
                    ufsTotal = ufs.size,
                    ufsDone = done.get(),
                    currentUf = dlUf ?: procList.firstOrNull(),
                    phase = combinedPhase,
                    downloadedBytes = if (ufs.size == 1) dlBytes else 0L,
                    totalBytes = if (ufs.size == 1) dlTotal else -1L,
                )
                store.updateSyncProgress(progress)
                notifications.notify(NOTIFICATION_ID, buildNotification(progress))
            }

            // Cap parallel CSV workers by CPU cores and heap budget (large states like SP use ~20 MB each)
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
            val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
            val maxByHeap = if (maxHeapMb >= 384L) 6 else 4
            val workerCount = ufs.size.coerceAtMost(cores.coerceAtMost(maxByHeap)).coerceAtLeast(1)

            val queue = Channel<Pair<String, File>>(Channel.UNLIMITED)
            try {
                coroutineScope {
                    // Stage 1: Download producer — immediately starts next state as soon as current ZIP finishes
                    launch(Dispatchers.IO) {
                        try {
                            for (uf in ufs) {
                                if (cancelled.get()) throw CancellationException()
                                activeDownloadUf.set(uf)
                                activeDownloadBytes.set(0L)
                                activeDownloadTotal.set(-1L)
                                activeDownloadPhase.set("requesting…")
                                emitProgress(force = true)

                                val zipFile = downloader.downloadUfZip(
                                    uf = uf,
                                    listener = object : AnatelDownloader.Listener {
                                        override fun onPhase(phase: String, downloadedBytes: Long, totalBytes: Long, processedSites: Int) {
                                            activeDownloadBytes.set(downloadedBytes)
                                            activeDownloadTotal.set(totalBytes)
                                            activeDownloadPhase.set(phase)
                                            emitProgress()
                                        }

                                        override fun isCancelled(): Boolean = cancelled.get()
                                    },
                                )
                                downloadedCount.incrementAndGet()
                                queue.send(uf to zipFile)
                                emitProgress(force = true)
                            }
                            activeDownloadUf.set(null)
                            activeDownloadBytes.set(0L)
                            activeDownloadTotal.set(-1L)
                            emitProgress(force = true)
                        } finally {
                            queue.close()
                        }
                    }

                    // Stage 2: Multi-core processing workers — process multiple states simultaneously
                    repeat(workerCount) {
                        launch(Dispatchers.Default) {
                            for ((uf, zipFile) in queue) {
                                if (cancelled.get()) {
                                    zipFile.delete()
                                    throw CancellationException()
                                }
                                processingUfs.add(uf)
                                emitProgress(force = true)
                                try {
                                    val sites = downloader.processUfZip(
                                        uf = uf,
                                        zipFile = zipFile,
                                        listener = object : AnatelDownloader.Listener {
                                            override fun onPhase(phase: String, downloadedBytes: Long, totalBytes: Long, processedSites: Int) {
                                                emitProgress()
                                            }

                                            override fun isCancelled(): Boolean = cancelled.get()
                                        },
                                    )
                                    if (cancelled.get()) throw CancellationException()
                                    store.saveUfSites(uf, sites, refreshCache = false)
                                    done.incrementAndGet()
                                } finally {
                                    processingUfs.remove(uf)
                                    emitProgress(force = true)
                                }
                            }
                        }
                    }
                }

                store.refreshPinCache()
                store.updateSyncProgress(
                    AnatelSyncProgress(
                        running = false,
                        ufsTotal = ufs.size,
                        ufsDone = done.get(),
                        phase = "Completed (${done.get()}/${ufs.size} states)",
                    ),
                )
            } catch (_: CancellationException) {
                if (done.get() > 0) store.refreshPinCache()
                store.updateSyncProgress(
                    AnatelSyncProgress(
                        running = false,
                        ufsTotal = ufs.size,
                        ufsDone = done.get(),
                        cancelled = true,
                        phase = "Cancelled",
                    ),
                )
            } catch (t: Throwable) {
                if (done.get() > 0) store.refreshPinCache()
                Log.e("AnatelSync", "Sync failed for $ufs", t)
                store.updateSyncProgress(
                    AnatelSyncProgress(
                        running = false,
                        ufsTotal = ufs.size,
                        ufsDone = done.get(),
                        error = t.message ?: t.javaClass.simpleName,
                        phase = "Sync failed",
                    ),
                )
            } finally {
                // Drain and clean up any unconsumed temp ZIPs if cancelled or errored
                while (true) {
                    val leftover = queue.tryReceive().getOrNull() ?: break
                    leftover.second.delete()
                }
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelled.set(true)
        job?.cancel()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "efira:anatel_sync").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L) // up to 60 min for full-Brazil sync
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    private fun ensureChannel() {
        notifications.deleteNotificationChannel("anatel_sync")
        notifications.deleteNotificationChannel("anatel_sync_v2")
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Anatel Database Sync",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Downloads and processes Anatel Licenciamento cell site files"
            setShowBadge(false)
        }
        notifications.createNotificationChannel(channel)
    }

    private fun buildNotification(progress: AnatelSyncProgress): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AnatelSyncService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (progress.ufsTotal > 1) {
            "Anatel Sync · ${progress.ufsDone}/${progress.ufsTotal} states"
        } else if (progress.currentUf != null) {
            "Anatel Sync · ${progress.currentUf}"
        } else {
            "Anatel Database Sync"
        }

        val text = if (progress.ufsTotal == 1 && progress.totalBytes > 0L) {
            val mb = progress.downloadedBytes / (1024.0 * 1024.0)
            val totalMb = progress.totalBytes / (1024.0 * 1024.0)
            String.format("%s %.1f / %.1f MB", progress.phase, mb, totalMb)
        } else {
            progress.phase
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tower)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            // Fixed timestamp from sync start: sits right next to ModemService, and stays older
            // than ModemService's live updates so it stays consistently in second place.
            .setWhen(if (syncStartMs > 0L) syncStartMs else System.currentTimeMillis())
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .addAction(0, "Cancel", cancelIntent)

        if (progress.totalBytes > 0L) {
            val pct = ((progress.downloadedBytes * 100L) / progress.totalBytes).toInt().coerceIn(0, 100)
            builder.setProgress(100, pct, false)
        } else if (progress.ufsTotal > 1) {
            builder.setProgress(progress.ufsTotal, progress.ufsDone, false)
        } else {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "anatel_sync_v3"
        private const val NOTIFICATION_ID = 4109
        private const val ACTION_CANCEL = "com.efira.app.anatel.ACTION_CANCEL"
        private const val EXTRA_UFS = "ufs"

        fun start(context: Context, ufs: List<String>) {
            val intent = Intent(context, AnatelSyncService::class.java)
                .putStringArrayListExtra(EXTRA_UFS, ArrayList(ufs))
            context.startForegroundService(intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, AnatelSyncService::class.java).setAction(ACTION_CANCEL)
            context.startService(intent)
        }
    }
}
