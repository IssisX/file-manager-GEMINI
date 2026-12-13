package com.issisx.filemanager

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.format.Formatter
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground dataSync service keeping verified Google Drive batch uploads alive across
 * screen lock, app switching, and Activity recreation. Access tokens live strictly in memory
 * for the duration of the active job and are never persisted or passed via Intent extras.
 */
class DriveTransferService : Service() {

    data class JobRequest(
        val token: String,
        val account: DriveOffload.Account,
        val root: File,
        val items: List<Recovery.Item>,
        val mirrorFolders: Boolean,
        val extraNotes: List<String> = emptyList(),
        val tokenRefresher: (() -> String?)? = null
    )

    data class ProgressState(
        val running: Boolean = false,
        val accountEmail: String = "",
        val currentIndex: Int = 0,
        val totalItems: Int = 0,
        val currentFileName: String = "",
        val stage: String = "",
        val itemSent: Long = 0L,
        val itemTotal: Long = 0L,
        val batchSent: Long = 0L,
        val batchTotal: Long = 0L,
        val lastResult: DriveOffload.BatchResult? = null,
        val lastExtraNotes: List<String> = emptyList(),
        val lastAccount: DriveOffload.Account? = null,
        val resultSequence: Long = 0L
    ) {
        val batchPercent: Int
            get() = if (batchTotal > 0L) ((batchSent * 100L) / batchTotal).toInt().coerceIn(0, 100)
            else if (running) 0 else 100
    }

    companion object {
        private const val CHANNEL_ID = "drive_transfers"
        private const val NOTIF_ID = 4201
        private const val ACTION_START = "com.issisx.filemanager.DRIVE_START"
        private const val ACTION_PAUSE = "com.issisx.filemanager.DRIVE_PAUSE"

        private val pendingJob = AtomicReference<JobRequest?>(null)
        private val activeClient = AtomicReference<DriveOffload?>(null)
        private val activeThread = AtomicReference<Thread?>(null)
        private val pauseRequested = AtomicBoolean(false)
        private val mainHandler = Handler(Looper.getMainLooper())
        private val listeners = CopyOnWriteArraySet<(ProgressState) -> Unit>()

        @Volatile
        var state: ProgressState = ProgressState()
            private set

        @Volatile
        var lastStartError: String? = null
            private set

        @Volatile
        internal var clientFactory: (JobRequest, OffloadJournal) -> DriveOffload = { req, journal ->
            DriveOffload(
                initialToken = req.token,
                journal = journal,
                tokenRefresher = req.tokenRefresher,
                expectedAccountId = req.account.id
            )
        }

        fun isRunning(): Boolean = state.running

        fun addListener(listener: (ProgressState) -> Unit) {
            listeners.add(listener)
            mainHandler.post { listener(state) }
        }

        fun removeListener(listener: (ProgressState) -> Unit) {
            listeners.remove(listener)
        }

        fun startBatch(context: Context, request: JobRequest): Boolean {
            if (state.running) {
                lastStartError = "A Drive transfer is already running"
                return false
            }
            if (!pendingJob.compareAndSet(null, request)) {
                lastStartError = "A Drive transfer is already starting"
                return false
            }
            pauseRequested.set(false)
            lastStartError = null
            val previousState = state
            publish(
                ProgressState(
                    running = true,
                    accountEmail = request.account.email,
                    totalItems = request.items.size,
                    stage = "Starting Google Drive batch…",
                    batchTotal = request.items.sumOf { it.bytes },
                    lastAccount = request.account,
                    resultSequence = previousState.resultSequence
                )
            )
            val intent = Intent(context.applicationContext, DriveTransferService::class.java).setAction(ACTION_START)
            return try {
                context.applicationContext.startForegroundService(intent)
                true
            } catch (_: Exception) {
                pendingJob.compareAndSet(request, null)
                pauseRequested.set(false)
                val msg = "Return to File Manager and tap Resume to start Google Drive upload"
                lastStartError = msg
                publish(previousState.copy(running = false, stage = msg))
                false
            }
        }

        fun requestPause() {
            pauseRequested.set(true)
            activeClient.get()?.cancel()
            activeThread.get()?.interrupt()
        }

        private fun publish(next: ProgressState) {
            state = next
            mainHandler.post {
                for (listener in listeners) listener(next)
            }
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var journal: OffloadJournal
    private lateinit var notificationManager: NotificationManager
    private var lastNotificationMs = 0L

    override fun onCreate() {
        super.onCreate()
        journal = OffloadJournal(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Google Drive transfers",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Progress and controls for verified Google Drive offloads"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                requestPause()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val job = pendingJob.getAndSet(null)
                if (job == null) {
                    if (!state.running) stopSelf(startId)
                    return START_NOT_STICKY
                }
                startForeground(
                    NOTIF_ID,
                    buildNotification("Preparing Drive upload…", "${job.items.size} files · ${job.account.email}", 0, indeterminate = true),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                executor.execute { runJob(job, startId) }
                return START_NOT_STICKY
            }
            else -> {
                if (!state.running) stopSelf(startId)
                return START_NOT_STICKY
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 enforces a 6-hour dataSync foreground timeout; pause cleanly so the user can resume.
        requestPause()
        stopSelf(startId)
    }

    private fun runJob(job: JobRequest, startId: Int) {
        activeThread.set(Thread.currentThread())
        val totalBytes = job.items.sumOf { it.bytes }
        var client: DriveOffload? = null
        var result: DriveOffload.BatchResult? = null
        try {
            if (pauseRequested.get()) {
                val unique = job.items.distinctBy { it.path }
                val queued = journal.enqueueBatch(job.account, unique)
                for (entry in queued) {
                    if (!entry.verified && !entry.removed) {
                        journal.save(
                            entry.copy(
                                status = OffloadJournal.Status.PAUSED,
                                lastError = "Paused; resume to continue",
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                }
                result = DriveOffload.BatchResult(
                    total = unique.size,
                    attempted = 0,
                    verified = 0,
                    failed = 0,
                    paused = unique.size,
                    cancelled = true,
                    blocker = null,
                    failures = emptyList()
                )
            } else {
                val created = clientFactory(job, journal)
                client = created
                activeClient.set(created)
                if (pauseRequested.get()) {
                    created.cancel()
                }
                result = created.uploadBatch(
                    root = job.root,
                    account = job.account,
                    items = job.items,
                    mirrorFolders = job.mirrorFolders,
                    listener = object : DriveOffload.BatchListener {
                        override fun onItemStage(index: Int, total: Int, item: Recovery.Item, stage: String) {
                            val next = state.copy(
                                running = true,
                                accountEmail = job.account.email,
                                currentIndex = index + 1,
                                totalItems = total,
                                currentFileName = item.file.name,
                                stage = stage,
                                batchTotal = totalBytes
                            )
                            publish(next)
                            updateNotificationThrottled(next, force = true)
                        }

                        override fun onItemProgress(
                            index: Int,
                            total: Int,
                            item: Recovery.Item,
                            itemSent: Long,
                            itemTotal: Long,
                            batchSent: Long,
                            batchTotal: Long
                        ) {
                            val next = state.copy(
                                running = true,
                                accountEmail = job.account.email,
                                currentIndex = index + 1,
                                totalItems = total,
                                currentFileName = item.file.name,
                                stage = "Uploading ${item.file.name}",
                                itemSent = itemSent,
                                itemTotal = itemTotal,
                                batchSent = batchSent,
                                batchTotal = batchTotal
                            )
                            publish(next)
                            updateNotificationThrottled(next, force = false)
                        }
                    }
                )
            }
        } catch (e: Exception) {
            result = DriveOffload.BatchResult(
                total = job.items.size,
                attempted = 0,
                verified = 0,
                failed = job.items.size,
                paused = 0,
                cancelled = false,
                blocker = e.message ?: e.javaClass.simpleName,
                failures = emptyList()
            )
        } finally {
            if (client != null) activeClient.compareAndSet(client, null)
            activeThread.compareAndSet(Thread.currentThread(), null)
            pauseRequested.set(false)
            Thread.interrupted()
            val finalResult = result ?: DriveOffload.BatchResult(job.items.size, 0, 0, 0, job.items.size, true, null, emptyList())
            val nextSeq = state.resultSequence + 1L
            val summary = buildString {
                append(finalResult.verified).append(" of ").append(finalResult.total).append(" verified")
                if (finalResult.cancelled) append(" · paused")
                if (finalResult.failed > 0) append(" · ").append(finalResult.failed).append(" failed")
                append(" · originals retained")
            }
            publish(
                ProgressState(
                    running = false,
                    accountEmail = job.account.email,
                    currentIndex = finalResult.attempted,
                    totalItems = finalResult.total,
                    stage = summary,
                    batchSent = if (finalResult.verified == finalResult.total) totalBytes else state.batchSent,
                    batchTotal = totalBytes,
                    lastResult = finalResult,
                    lastExtraNotes = job.extraNotes,
                    lastAccount = job.account,
                    resultSequence = nextSeq
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
    }

    private fun updateNotificationThrottled(current: ProgressState, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotificationMs < 400L) return
        lastNotificationMs = now
        val title = "Drive ${current.currentIndex}/${current.totalItems} · ${current.batchPercent}%"
        val text = if (current.itemTotal > 0L) {
            "${current.currentFileName} · ${Formatter.formatFileSize(this, current.itemSent)} / ${Formatter.formatFileSize(this, current.itemTotal)}"
        } else {
            current.stage
        }
        try {
            notificationManager.notify(
                NOTIF_ID,
                buildNotification(title, text, current.batchPercent, indeterminate = current.batchTotal == 0L)
            )
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS declined; foreground service still keeps transfer alive.
        }
    }

    private fun buildNotification(title: String, text: String, percent: Int, indeterminate: Boolean): Notification {
        val openIntent = Intent(this, RecoveryActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("open_page", "Drive")
        val openPending = PendingIntent.getActivity(
            this,
            101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = Intent(this, DriveTransferService::class.java).setAction(ACTION_PAUSE)
        val pausePending = PendingIntent.getService(
            this,
            102,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_outline)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
            .setContentIntent(openPending)
            .addAction(Notification.Action.Builder(null, "Pause", pausePending).build())
            .build()
    }

    override fun onDestroy() {
        if (state.running) requestPause()
        executor.shutdown()
        journal.close()
        super.onDestroy()
    }
}
