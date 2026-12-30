package com.actionanand.ar.dropboxsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.VectorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.format.Formatter
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

internal class TransferServiceEntry(
    val operation: RunningBackup,
    val state: StateFlow<BackupOperationState?>,
    val noticeScope: String? = null,
    val cancel: (interrupted: Boolean) -> Boolean,
) {
    val notificationId = operation.notificationId
    val token = UUID.randomUUID().toString()
    private val tag = "ar.backup.transfer.$token"
    private val waitingTag = "$tag.waiting"
    private var foreground = false
    private var showingWait = false
    private var stopped = false
    private var closed = false
    private var observer: Job? = null

    @Synchronized
    fun observe(job: Job) {
        if (closed) job.cancel() else observer = job
    }

    @Synchronized
    fun promote(context: Context, start: (Notification) -> Unit): Boolean {
        val current = state.value?.takeIf { !stopped && it.id == operation.id && it.active } ?: return false
        val manager = context.getSystemService(NotificationManager::class.java)
        // Android requires an untagged ID for startForeground. Avoid replacing a host notice.
        if (manager.activeNotifications.any { it.id == notificationId && it.tag == null &&
                it.notification.extras.getString(TRANSFER_TOKEN) != token }) return false
        ensureTransferChannel(context, manager)
        start(transferNotification(context, this, current))
        foreground = true
        notificationCall { manager.cancel(tag, notificationId) }
        return true
    }

    @Synchronized
    fun postProgress(context: Context) {
        val current = state.value?.takeIf { !stopped && it.id == operation.id && (it.active || it.canCancel) } ?: return
        notificationCall {
            val manager = context.getSystemService(NotificationManager::class.java)
            val waiting = !current.active
            if (waiting != showingWait) {
                manager.cancel(if (waiting) tag else waitingTag, notificationId)
                showingWait = waiting
            }
            val noticeTag = if (waiting) waitingTag else tag
            if (manager.areNotificationsEnabled()) {
                ensureTransferChannel(context, manager)
                manager.notify(if (foreground) null else noticeTag, notificationId, transferNotification(context, this, current))
            } else if (!foreground) manager.cancel(noticeTag, notificationId)
        }
    }

    @Synchronized
    fun stopProgress(context: Context) {
        if (stopped) return
        stopped = true
        val manager = context.getSystemService(NotificationManager::class.java)
        notificationCall { manager.cancel(tag, notificationId) }
        notificationCall { manager.cancel(waitingTag, notificationId) }
    }

    @Synchronized
    fun finish(context: Context, final: BackupOperationState?, backup: BackupOutcome?) {
        if (closed) return
        closed = true
        stopProgress(context)
        observer?.cancel()
        observer = null
        val options = operation.options
        val show = final != null && when (final.status) {
            BackupOperationStatus.REVIEW_REQUIRED -> true
            BackupOperationStatus.COMPLETED -> options.notifyOnCompletion && final.type != BackupOperationType.DISCOVERY
            BackupOperationStatus.CANCELLED -> false
            else -> options.notifyOnFailure
        }
        if (show) notificationCall {
            if (!operation.authorized() || !options.isAuthorized()) return@notificationCall
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.areNotificationsEnabled()) {
                ensureTransferChannel(context, manager)
                manager.notify("$tag.result", notificationId, transferNotification(context, this, requireNotNull(final), backup))
            }
        }
    }
}

/** Android-owned lifetime for a transfer requested while the host is visible. */
class BackupTransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = linkedMapOf<String, Pair<TransferServiceEntry, Job>>()
    private val manager get() = getSystemService(NotificationManager::class.java)
    private var primary: String? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val id = intent?.getStringExtra(ID)
        val entry = id?.let(entries::get)
        val current = entry?.state?.value?.takeIf { it.id == id && it.active }
        if (id == null || entry == null || current == null) {
            if (jobs.isEmpty()) finishUnclaimedStart(startId)
            return START_NOT_STICKY
        }
        if (id in jobs) return START_NOT_STICKY
        var started = primary != null
        notificationCall {
            if (started) entry.postProgress(this) else started = promote(entry)
        }
        if (!started) {
            entry.operation.foreground.complete(false)
            if (jobs.isEmpty()) finishUnclaimedStart(startId)
            return START_NOT_STICKY
        }
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val progress = launch {
                entry.state.collect {
                    entry.postProgress(this@BackupTransferService)
                    delay(500)
                }
            }
            try {
                entry.operation.terminal.await()
            } finally {
                progress.cancel()
                complete(id)
            }
        }
        jobs[id] = entry to job
        job.start()
        entry.operation.foreground.complete(true)
        return START_NOT_STICKY
    }

    private fun promote(entry: TransferServiceEntry): Boolean {
        val started = entry.promote(this) { notice ->
            if (Build.VERSION.SDK_INT >= 29) startForeground(entry.notificationId, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(entry.notificationId, notice)
        }
        if (started) primary = entry.operation.id
        return started
    }

    private fun finishUnclaimedStart(startId: Int) {
        // Android can deliver the start after an in-process timeout disposed
        // its entry. Acknowledge the start before stopping this empty service.
        try {
            notificationCall {
                ensureTransferChannel(this, manager)
                val notice = Notification.Builder(this, CHANNEL)
                    .setContentTitle(getString(R.string.ar_transfer_channel))
                    .setSmallIcon(transferIcon(this, 0))
                    .setVisibility(Notification.VISIBILITY_PRIVATE).build()
                val occupied = manager.activeNotifications.filter { it.tag == null }.map { it.id }.toSet()
                val id = generateSequence(::nextTransferNotificationId).first { it !in occupied }
                if (Build.VERSION.SDK_INT >= 29) startForeground(id, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else startForeground(id, notice)
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        } finally {
            stopSelf(startId)
        }
    }

    private fun complete(id: String) {
        val (entry, _) = jobs.remove(id) ?: return
        entry.stopProgress(this)
        if (primary == id) {
            notificationCall { stopForeground(STOP_FOREGROUND_REMOVE) }
            primary = null
            var promoted = false
            notificationCall { promoted = jobs.values.any { (other, _) -> promote(other) } }
            if (!promoted && jobs.isNotEmpty()) interrupt()
        }
        // A new start can already be queued in Android while the old operation finishes.
        if (jobs.isEmpty()) stopSelf(lastStartId)
    }

    private fun interrupt() {
        val interrupted = jobs.values.toList()
        jobs.clear()
        primary = null
        interrupted.forEach { (entry, job) ->
            entry.stopProgress(this)
            entry.cancel(true)
            job.cancel()
        }
        notificationCall { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        try { interrupt() } finally { stopSelf() }
    }

    override fun onDestroy() {
        try { interrupt() } finally {
            scope.cancel()
            super.onDestroy()
        }
    }

    internal companion object {
        const val ID = "ar.operation"
        internal const val CHANNEL = BackupOperationOptions.NOTIFICATION_CHANNEL_ID
        private val entries = ConcurrentHashMap<String, TransferServiceEntry>()
        private val recoveredWaiting = mutableMapOf<String, MutableList<Pair<String?, Int>>>()
        private var reconciled = false

        @Synchronized
        fun register(context: Context, entry: TransferServiceEntry): Boolean {
            if (entries.putIfAbsent(entry.operation.id, entry) != null) return false
            retireRecoveredWait(context, entry.noticeScope ?: entry.operation.id)
            return true
        }

        @Synchronized
        fun retireRecoveredWait(context: Context, scope: String?) {
            recoveredWaiting.remove(scope)?.forEach { (tag, id) ->
                notificationCall { context.getSystemService(NotificationManager::class.java).cancel(tag, id) }
            }
        }
        fun finish(context: Context, operation: RunningBackup, state: BackupOperationState?, backup: BackupOutcome?) {
            val entry = entries[operation.id]?.takeIf { it.operation.terminal === operation.terminal } ?: return
            try { entry.finish(context, state, backup) } finally { entries.remove(operation.id, entry) }
        }
        fun publishWaiting(context: Context, operation: RunningBackup) {
            entries[operation.id]?.takeIf { it.operation.terminal === operation.terminal }?.postProgress(context)
        }
        fun cancel(id: String, token: String) { entries[id]?.takeIf { it.token == token }?.cancel?.invoke(false) }

        @Synchronized
        fun reconcile(context: Context) {
            if (reconciled) return
            reconcileOrphans(context)
            reconciled = true
        }

        // Called once before any operation in the default process. Kept separately for restart fixtures.
        @Synchronized
        internal fun reconcileOrphans(context: Context) = notificationCall {
            val manager = context.getSystemService(NotificationManager::class.java)
            for (notice in manager.activeNotifications) {
                val notification = notice.notification
                if (notification.channelId != CHANNEL) continue
                val extras = notification.extras
                val id = extras.getString(ID)
                val token = extras.getString(TRANSFER_TOKEN)
                if (id != null && token != null && entries[id]?.token == token) continue
                val kind = extras.getString(TRANSFER_KIND)
                val ongoing = notification.flags and Notification.FLAG_ONGOING_EVENT != 0
                if (kind == PROGRESS || kind == null && notice.tag == null &&
                    (notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 || ongoing &&
                        (extras.getInt(Notification.EXTRA_PROGRESS_MAX) > 0 ||
                            extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)))) {
                    notificationCall { manager.cancel(notice.tag, notice.id) }
                } else if (kind == WAITING || kind == null && notice.tag == null && ongoing &&
                    !notification.actions.isNullOrEmpty()) {
                    // Keep the waiting status after restart. Its in-process cancel action has expired.
                    val recoveredTag = if (ongoing || !notification.actions.isNullOrEmpty()) {
                        // A recovered Builder can retain the original action array even with no new actions.
                        val passive = notification.clone().apply {
                            actions = null
                            flags = flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR).inv()
                        }
                        // An update to the old key can be dropped by Android's progress update rate limiter.
                        val replacement = "ar.backup.recovered.${UUID.randomUUID()}"
                        notificationCall { manager.cancel(notice.tag, notice.id) }
                        notificationCall { manager.notify(replacement, notice.id, passive) }
                        replacement
                    } else notice.tag
                    val scope = extras.getString(TRANSFER_SCOPE) ?: id
                    if (scope != null) recoveredWaiting.getOrPut(scope) { mutableListOf() }.add(recoveredTag to notice.id)
                }
            }
        }
    }
}

internal const val TRANSFER_TOKEN = "ar.operation.token"
internal const val TRANSFER_KIND = "ar.operation.kind"
private const val TRANSFER_SCOPE = "ar.operation.scope"
internal const val PROGRESS = "progress"
internal const val WAITING = "waiting"
internal const val TERMINAL = "terminal"
private val nextNotice = AtomicInteger(Random.nextInt(1_000_000, 1_000_000_000))
internal fun nextTransferNotificationId() = nextNotice.getAndIncrement()

private inline fun notificationCall(action: () -> Unit) {
    try { action() }
    catch (error: CancellationException) { throw error }
    catch (error: RuntimeException) { Log.w("ARBackupNotice", "Android notification update failed", error) }
}

internal fun ensureTransferChannel(context: Context, manager: NotificationManager) {
    manager.createNotificationChannel(NotificationChannel(BackupTransferService.CHANNEL,
        context.getString(R.string.ar_transfer_channel), NotificationManager.IMPORTANCE_LOW))
}

class BackupOperationCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(BackupTransferService.ID) ?: return
        val uri = intent.data?.takeIf { it.scheme == "ar-backup-operation" } ?: return
        BackupTransferService.cancel(id, uri.schemeSpecificPart)
    }
}

internal fun transferNotification(context: Context, entry: TransferServiceEntry, state: BackupOperationState,
    backup: BackupOutcome? = null): Notification = with(context) {
    val app = applicationInfo.loadLabel(packageManager)
    val title = getString(if (state.type == BackupOperationType.PREVIEW || state.type == BackupOperationType.RESTORE)
        R.string.ar_transfer_restore else R.string.ar_transfer_backup, app)
    val transfer = state.transfer?.takeIf { state.active && it.totalBytes > 0 }
    val stage = getString(when {
        state.status == BackupOperationStatus.COMPLETED && backup?.uploaded != null -> R.string.ar_transfer_backup_completed
        state.status == BackupOperationStatus.COMPLETED && backup?.check?.decision == SyncDecision.CURRENT -> R.string.ar_transfer_up_to_date
        state.status == BackupOperationStatus.COMPLETED && backup?.check?.decision == SyncDecision.UPLOAD -> R.string.ar_transfer_backup_needed
        else -> backupOperationStatusResource(state)
    })
    val line = if (transfer == null) stage else getString(R.string.ar_transfer_bytes, stage,
        Formatter.formatFileSize(this, transfer.bytesTransferred), Formatter.formatFileSize(this, transfer.totalBytes))
    val builder = Notification.Builder(this, BackupTransferService.CHANNEL)
        .setSmallIcon(transferIcon(this, entry.operation.options.notificationIcon))
        .setContentTitle(title).setContentText(line).setStyle(Notification.BigTextStyle().bigText(line))
        .setOngoing(state.active || state.canCancel).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
        .addExtras(Bundle().apply {
            putString(BackupTransferService.ID, state.id)
            putString(TRANSFER_TOKEN, entry.token)
            putString(TRANSFER_SCOPE, entry.noticeScope)
            putString(TRANSFER_KIND, when {
                state.active -> PROGRESS
                state.status == BackupOperationStatus.WAITING_FOR_NETWORK && state.canCancel -> WAITING
                else -> TERMINAL
            })
        })
    packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
        builder.setContentIntent(PendingIntent.getActivity(this, entry.notificationId, launch, PendingIntent.FLAG_IMMUTABLE))
    }
    if (state.active) {
        val percent = transfer?.let { ((it.bytesTransferred.toDouble() / it.totalBytes) * 100).toInt().coerceIn(0, 100) }
        builder.setProgress(100, percent ?: 0, percent == null)
    }
    if (state.canCancel) {
        val request = Intent(this, BackupOperationCancelReceiver::class.java)
            .setData(Uri.fromParts("ar-backup-operation", entry.token, null)).putExtra(BackupTransferService.ID, state.id)
        val pending = PendingIntent.getBroadcast(this, entry.notificationId, request, PendingIntent.FLAG_IMMUTABLE)
        builder.addAction(Notification.Action.Builder(null, getString(if (state.type == BackupOperationType.PREVIEW ||
            state.type == BackupOperationType.RESTORE) R.string.ar_transfer_cancel_restore else R.string.ar_transfer_cancel_backup), pending).build())
    }
    builder.build()
}

private fun transferIcon(context: Context, configured: Int): Int {
    fun drawable(id: Int) = try {
        if (id == 0) null else context.getDrawable(id)
    } catch (_: Resources.NotFoundException) { null }
    val selected = drawable(configured)
    if (selected is VectorDrawable || selected is BitmapDrawable) return configured
    val applicationIcon = context.applicationInfo.icon
    if (drawable(applicationIcon) is VectorDrawable) return applicationIcon
    return R.drawable.ar_backup_notification
}

fun backupOperationStatusResource(state: BackupOperationState): Int = when (state.status) {
    BackupOperationStatus.REVIEW_REQUIRED -> R.string.ar_transfer_review
    BackupOperationStatus.WAITING_FOR_NETWORK -> if (state.error == SyncError.RATE_LIMITED)
        R.string.ar_transfer_rate_limited else R.string.ar_transfer_network
    BackupOperationStatus.RECOVERY_REQUIRED -> R.string.ar_transfer_recovery
    BackupOperationStatus.COMPLETED -> R.string.ar_transfer_completed
    BackupOperationStatus.CANCELLED -> R.string.ar_transfer_cancelled
    BackupOperationStatus.INTERRUPTED -> R.string.ar_transfer_interrupted
    BackupOperationStatus.FAILED -> R.string.ar_transfer_failed
    else -> when (state.payloadStage) {
        BackupPayloadStage.PREPARING -> R.string.ar_transfer_preparing
        BackupPayloadStage.COMPRESSING -> R.string.ar_transfer_compressing
        BackupPayloadStage.ENCRYPTING -> R.string.ar_transfer_encrypting
        BackupPayloadStage.PROTECTING -> R.string.ar_transfer_protecting
        BackupPayloadStage.VALIDATING -> R.string.ar_transfer_validating
        null -> transferStageResource(state.stage)
    }
}

private fun transferStageResource(stage: SyncStage): Int = when (stage) {
        SyncStage.LISTING -> R.string.ar_transfer_listing
        SyncStage.DOWNLOADING -> R.string.ar_transfer_downloading
        SyncStage.UPLOADING -> R.string.ar_transfer_uploading
        SyncStage.VERIFYING -> R.string.ar_transfer_verifying
        SyncStage.RESTORING -> R.string.ar_transfer_restoring
        SyncStage.RETENTION -> R.string.ar_transfer_retention
        SyncStage.IDLE -> R.string.ar_transfer_preparing
}
