package com.actionanand.ar.dropboxsync.sample

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.actionanand.ar.dropboxsync.RestoreGuard
import com.actionanand.ar.dropboxsync.RestoreMode
import com.actionanand.ar.dropboxsync.compose.ManualBackupControls
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

@Composable
internal fun ManualNotesBackups(app: NotesApplication) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    var ready by remember { mutableStateOf<ByteArray?>(null) }
    var saved by remember { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose { ready?.fill(0); picking?.cancel() }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picking?.complete(it) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = ready
        if (uri != null && bytes != null) {
            val export = bytes.copyOf()
            scope.launch {
                saving = true
                try {
                    withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openOutputStream(uri) ?: throw IOException()
                        stream.use { it.write(export) }
                    }
                    saved = uri
                    ready?.fill(0)
                    ready = null
                    message = context.getString(R.string.sample_manual_saved)
                } catch (_: IOException) {
                    message = context.getString(R.string.sample_manual_write_failed)
                } finally { export.fill(0); saving = false }
            }
        }
    }
    ManualBackupControls(
        manager = app.manual,
        createPayload = { app.notes.encode(app.notes.snapshot()) },
        onBackupReady = { bytes ->
            ready?.fill(0)
            ready = bytes
            saved = null
            message = null
        },
        readBackup = {
            val selection = CompletableDeferred<Uri?>()
            picking = selection
            try {
                open.launch(arrayOf("*/*"))
                selection.await()?.let { uri ->
                    withContext(Dispatchers.IO) {
                        val input = context.contentResolver.openInputStream(uri) ?: throw IOException()
                        // Read one byte beyond the bound so the library can report TOO_LARGE.
                        input.use {
                            val limit = app.manual.config.maxStoredBytes + 1
                            val output = ByteArrayOutputStream()
                            val buffer = ByteArray(16 * 1024)
                            while (output.size() < limit) {
                                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - output.size()).toInt())
                                if (count <= 0) break
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray()
                        }
                    }
                }
            } finally { if (picking === selection) picking = null }
        },
        onRestoreDecoded = { bytes ->
            val incoming = try { app.notes.decode(bytes).also(app.notes::validate) }
                catch (_: Exception) { message = context.getString(R.string.sample_manual_invalid_notes); null }
                finally { bytes.fill(0) }
            if (incoming != null) scope.launch {
                preview = app.notes.fingerprint(app.notes.snapshot()) to incoming
            }
        },
    )
    if (ready != null) {
        Text(stringResource(R.string.sample_manual_ready))
        TextButton({ save.launch("Notes.backup") }, enabled = !saving) { Text(stringResource(R.string.sample_manual_save)) }
    }
    saved?.let { uri ->
        TextButton({
            val intent = Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(intent, null))
        }) { Text(stringResource(R.string.sample_manual_share)) }
    }
    message?.let { Text(it) }
    preview?.let { (fingerprint, incoming) ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(stringResource(R.string.sample_manual_review)) },
            text = { Text(stringResource(R.string.sample_manual_replace_question, incoming.size)) },
            confirmButton = {
                TextButton({
                    preview = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                app.notes.applyRestore(incoming, RestoreMode.REPLACE, RestoreGuard { check(it == fingerprint) })
                            }
                            message = context.getString(R.string.sample_manual_restored, incoming.size)
                        } catch (_: IllegalStateException) {
                            message = context.getString(R.string.sample_manual_restore_retry)
                        }
                    }
                }) { Text(stringResource(R.string.sample_manual_replace)) }
            },
            dismissButton = { TextButton({ preview = null }) { Text(stringResource(R.string.sample_manual_cancel)) } },
        )
    }
}
