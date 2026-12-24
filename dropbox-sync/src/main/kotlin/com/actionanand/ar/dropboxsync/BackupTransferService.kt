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
import android.os.IBinder
import android.text.format.Formatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

internal class TransferServiceEntry(
    val operation: RunningBackup,
    val state: StateFlow<BackupOperationState?>,
    val cancel: (interrupted: Boolean) -> Boolean,
) {
    val notificationId = operation.notificationId
}

/** Android-owned lifetime for a transfer requested while the host is visible. */
class BackupTransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = linkedMapOf<String, Pair<TransferServiceEntry, Job>>()
    private val manager get() = getSystemService(NotificationManager::class.java)
    private var primary: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(ID)
        val entry = id?.let(entries::get)
        val current = entry?.state?.value?.takeIf { it.id == id && it.active }
        if (id == null || entry == null || current == null) {
            if (jobs.isEmpty()) finishUnclaimedStart(startId)
            return START_NOT_STICKY
        }
        if (id in jobs) return START_NOT_STICKY
        try {
            ensureTransferChannel(this, manager)
            if (primary == null) promote(entry, current)
            else manager.notify(entry.notificationId, transferNotification(this, entry, current))
        } catch (_: IllegalStateException) {
            entry.operation.foreground.complete(false)
            if (jobs.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        } catch (_: SecurityException) {
            entry.operation.foreground.complete(false)
            if (jobs.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            entry.state.collect { state ->
                if (state == null || state.id != id || !state.active) {
                    complete(id, entry.operation.terminal.await())
                } else {
                    postTransfer(this@BackupTransferService, manager, entry, state)
                    delay(500)
                }
            }
        }
        jobs[id] = entry to job
        job.start()
        entry.operation.foreground.complete(true)
        return START_NOT_STICKY
    }

    private fun promote(entry: TransferServiceEntry, state: BackupOperationState) {
        val notice = transferNotification(this, entry, state)
        if (Build.VERSION.SDK_INT >= 29) startForeground(entry.notificationId, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(entry.notificationId, notice)
        primary = entry.operation.id
    }

    private fun finishUnclaimedStart(startId: Int) {
        // Android can deliver the start after an in-process timeout disposed
        // its entry. Acknowledge the start before stopping this empty service.
        try {
            ensureTransferChannel(this, manager)
            val notice = Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(R.string.ar_transfer_channel))
                .setSmallIcon(transferIcon(this, 0))
                .setVisibility(Notification.VISIBILITY_PRIVATE).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(UNCLAIMED, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(UNCLAIMED, notice)
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: IllegalStateException) {
            // The process no longer has an eligible foreground-service start.
        } catch (_: SecurityException) {
            // The host's foreground service permissions are unavailable.
        } finally {
            stopSelf(startId)
        }
    }

    private fun complete(id: String, state: BackupOperationState?) {
        val (entry, job) = jobs.remove(id) ?: return
        job.cancel()
        if (primary == id) {
            stopForeground(STOP_FOREGROUND_DETACH)
            primary = null
            val next = jobs.values.firstOrNull { (other, _) -> other.state.value?.active == true }?.first
            if (next != null) {
                try { promote(next, requireNotNull(next.state.value)) }
                catch (_: IllegalStateException) { interrupt() }
                catch (_: SecurityException) { interrupt() }
            }
        }
        finishTransferNotification(this, manager, entry, state)
        if (jobs.isEmpty()) stopSelf()
    }

    private fun interrupt() {
        jobs.values.forEach { (entry, _) -> entry.cancel(true) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) = interrupt()

    override fun onDestroy() {
        jobs.values.forEach { (entry, _) -> entry.cancel(true); manager.cancel(entry.notificationId) }
        scope.cancel()
        super.onDestroy()
    }

    internal companion object {
        const val ID = "ar.operation"
        internal const val CHANNEL = BackupOperationOptions.NOTIFICATION_CHANNEL_ID
        private const val UNCLAIMED = 40999
        private val entries = ConcurrentHashMap<String, TransferServiceEntry>()
        fun register(entry: TransferServiceEntry): Boolean = entries.putIfAbsent(entry.operation.id, entry) == null
        fun unregister(id: String) { entries.remove(id) }
        fun cancel(id: String) { entries[id]?.cancel?.invoke(false) }
    }
}

internal fun ensureTransferChannel(context: Context, manager: NotificationManager) {
    manager.createNotificationChannel(NotificationChannel(BackupTransferService.CHANNEL,
        context.getString(R.string.ar_transfer_channel), NotificationManager.IMPORTANCE_LOW))
}

internal fun postTransfer(context: Context, manager: NotificationManager, entry: TransferServiceEntry, state: BackupOperationState) {
    try {
        manager.notify(entry.notificationId, transferNotification(context, entry, state))
    } catch (_: SecurityException) {
        // Android can revoke ordinary notification visibility while a transfer is in flight.
    }
}

internal fun finishTransferNotification(
    context: Context, manager: NotificationManager, entry: TransferServiceEntry, state: BackupOperationState?,
) {
    val options = entry.operation.options
    val show = state != null && entry.operation.authorized() && entry.operation.options.isAuthorized() && when (state.status) {
        BackupOperationStatus.REVIEW_REQUIRED -> true
        BackupOperationStatus.COMPLETED -> options.notifyOnCompletion && state.type != BackupOperationType.DISCOVERY
        BackupOperationStatus.CANCELLED -> false
        else -> options.notifyOnFailure
    }
    if (show && manager.areNotificationsEnabled()) postTransfer(context, manager, entry, requireNotNull(state))
    else manager.cancel(entry.notificationId)
}

class BackupOperationCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(BackupTransferService.ID) ?: return
        if (intent.data?.schemeSpecificPart == id) BackupTransferService.cancel(id)
    }
}

internal fun transferNotification(context: Context, entry: TransferServiceEntry, state: BackupOperationState): Notification = with(context) {
    val app = applicationInfo.loadLabel(packageManager)
    val title = getString(if (state.type == BackupOperationType.PREVIEW || state.type == BackupOperationType.RESTORE)
        R.string.ar_transfer_restore else R.string.ar_transfer_backup, app)
    val transfer = state.transfer?.takeIf { it.totalBytes > 0 }
    val stage = getString(backupOperationStatusResource(state))
    val line = if (transfer == null) stage else getString(R.string.ar_transfer_bytes, stage,
        Formatter.formatFileSize(this, transfer.bytesTransferred), Formatter.formatFileSize(this, transfer.totalBytes))
    val builder = Notification.Builder(this, BackupTransferService.CHANNEL)
        .setSmallIcon(transferIcon(this, entry.operation.options.notificationIcon))
        .setContentTitle(title).setContentText(line).setStyle(Notification.BigTextStyle().bigText(line))
        .setOngoing(state.active || state.canCancel).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
    packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
        builder.setContentIntent(PendingIntent.getActivity(this, entry.notificationId, launch, PendingIntent.FLAG_IMMUTABLE))
    }
    if (state.active) {
        val percent = transfer?.let { ((it.bytesTransferred.toDouble() / it.totalBytes) * 100).toInt().coerceIn(0, 100) }
        builder.setProgress(100, percent ?: 0, percent == null)
    }
    if (state.canCancel) {
        val request = Intent(this, BackupOperationCancelReceiver::class.java)
            .setData(Uri.fromParts("ar-backup-operation", state.id, null)).putExtra(BackupTransferService.ID, state.id)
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
