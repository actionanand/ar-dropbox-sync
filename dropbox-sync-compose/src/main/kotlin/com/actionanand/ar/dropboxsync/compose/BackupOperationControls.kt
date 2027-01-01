package com.actionanand.ar.dropboxsync.compose

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.actionanand.ar.dropboxsync.BackupOperationHandle
import com.actionanand.ar.dropboxsync.BackupOperationState
import com.actionanand.ar.dropboxsync.BackupOperationStatus
import com.actionanand.ar.dropboxsync.BackupOperationType
import com.actionanand.ar.dropboxsync.DropboxSync
import com.actionanand.ar.dropboxsync.R as NativeR
import com.actionanand.ar.dropboxsync.SyncResult
import com.actionanand.ar.dropboxsync.backupOperationStatusResource
import kotlinx.coroutines.delay

internal suspend fun <T> SyncResult<BackupOperationHandle<T>>.awaitOperation(): SyncResult<T> =
    when (this) {
        is SyncResult.Success -> value.await()
        is SyncResult.Failure -> this
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackupOperationControls(sync: DropboxSync<*>, operation: BackupOperationState, label: @Composable (Int) -> String) {
    val context = LocalContext.current
    val restore = operation.type == BackupOperationType.RESTORE || operation.type == BackupOperationType.PREVIEW
    val title = label(if (restore) NativeR.string.ar_transfer_restore_title else NativeR.string.ar_transfer_backup_title)
    val stage = label(backupOperationStatusResource(operation))
    val cancel = label(if (restore) NativeR.string.ar_transfer_cancel_restore else NativeR.string.ar_transfer_cancel_backup)
    val transfer = operation.transfer?.takeIf {
        operation.active && it.totalBytes > 0 &&
            !(operation.stage == com.actionanand.ar.dropboxsync.SyncStage.DOWNLOADING && it.bytesTransferred >= it.totalBytes)
    }
    val fraction = transfer?.let { (it.bytesTransferred.toDouble() / it.totalBytes).toFloat().coerceIn(0f, 1f) }
    var viewed by remember(operation.id) { mutableStateOf(false) }
    LaunchedEffect(operation.id, operation.active, operation.minimized, viewed) {
        if (operation.active && !operation.minimized && !viewed) {
            sync.remainingForegroundWaitMillis(operation.id)?.let {
                delay(it)
                sync.setOperationMinimized(operation.id, true)
            }
        }
    }
    val content: @Composable () -> Unit = {
        Column {
            Text(stage)
            if (transfer != null) {
                Text(Formatter.formatFileSize(context, transfer.bytesTransferred) + " / " +
                    Formatter.formatFileSize(context, transfer.totalBytes))
            }
            if (operation.active) {
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth())
            }
        }
    }
    content()
    if (operation.active && (operation.background || operation.status == BackupOperationStatus.STARTING)) {
        val minimize = { viewed = false; sync.setOperationMinimized(operation.id, true); Unit }
        if (operation.minimized && !viewed) {
            FlowRow {
                TextButton({ viewed = true }) { Text(label(NativeR.string.ar_transfer_view)) }
                if (operation.canCancel) TextButton({ sync.cancelOperation(operation.id) }) { Text(cancel) }
            }
        } else {
            AlertDialog(onDismissRequest = minimize, title = { Text(title) }, text = content,
                confirmButton = { TextButton(minimize) { Text(label(NativeR.string.ar_transfer_background)) } },
                dismissButton = {
                    if (operation.canCancel) TextButton({ sync.cancelOperation(operation.id) }) { Text(cancel) }
                })
        }
    } else if (operation.canCancel) {
        TextButton({ sync.cancelOperation(operation.id) }) { Text(cancel) }
    }
}
