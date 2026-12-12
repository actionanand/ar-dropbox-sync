package com.actionanand.ar.dropboxsync.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.actionanand.ar.dropboxsync.DropboxSync
import com.actionanand.ar.dropboxsync.SyncResult
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackupPreferenceControls(sync: DropboxSync<*>, busy: Boolean, label: @Composable (Int) -> String) {
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf<Boolean?>(null) }
    var input by remember { mutableStateOf("") }
    var initial by remember { mutableStateOf<Long?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    val policy = sync.preferencePolicy
    val mib = 1024L * 1024
    for (retention in listOf(false, true)) {
        val enabled = if (retention) policy.showRetentionSettings && policy.allowRetentionChanges && sync.config.retentionEnabled
            else policy.showSizeSettings && policy.allowSizeChanges
        if (!enabled) continue
        TextButton(enabled = !busy, onClick = {
            scope.launch {
                val result = sync.backupPreferences()
                if (result is SyncResult.Success) {
                    initial = if (retention) result.value.retentionCount?.toLong() else result.value.maxBackupBytes
                    input = initial?.toString().orEmpty()
                    confirmed = false
                    edit = retention
                }
            }
        }) { Text(label(if (retention) R.string.ar_dropbox_retention_limit else R.string.ar_dropbox_size_limit)) }
    }
    val retention = edit ?: return
    val maximum = if (retention) policy.hardMaxRetentionCount?.toLong() else policy.hardMaxBackupBytes
    val number = input.toLongOrNull()
    val valid = if (input.isBlank()) maximum == null else number != null && number > 0 &&
        (maximum == null || number <= maximum) && (!retention || number <= Int.MAX_VALUE)
    val tighter = retention && number != null && (initial?.let { number < it } ?: true)
    val presets = if (retention) listOf(1L, 3L, 5L, 10L, 20L) else listOf(20 * mib, 64 * mib, 256 * mib)
    AlertDialog(
        onDismissRequest = { edit = null },
        title = { Text(label(if (retention) R.string.ar_dropbox_retention_limit else R.string.ar_dropbox_size_limit)) },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (maximum == null) FilterChip(input.isBlank(), { input = ""; confirmed = false },
                        { Text(label(R.string.ar_dropbox_unlimited)) })
                    presets.filter { maximum == null || it <= maximum }.forEach {
                        FilterChip(number == it, { input = it.toString(); confirmed = false }, {
                            Text(if (retention) it.toString() else "${it / mib} MiB")
                        })
                    }
                }
                OutlinedTextField(input, { input = it.filter(Char::isDigit).take(19); confirmed = false },
                    label = { Text(label(if (retention) R.string.ar_dropbox_custom_count else R.string.ar_dropbox_custom_bytes)) },
                    singleLine = true, isError = !valid)
                if (tighter) {
                    Row {
                        Checkbox(confirmed, { confirmed = it })
                        Text(label(R.string.ar_dropbox_confirm_retention))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid && (!tighter || confirmed), onClick = {
                edit = null
                scope.launch {
                    if (retention) sync.setBackupRetention(number?.toInt(), confirmed)
                    else sync.setBackupSizeLimit(number)
                }
            }) { Text(label(R.string.ar_dropbox_save)) }
        },
        dismissButton = { TextButton({ edit = null }) { Text(label(R.string.ar_dropbox_cancel)) } },
    )
}
