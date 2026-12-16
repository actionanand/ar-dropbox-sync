package com.actionanand.ar.dropboxsync.sample

import android.content.ActivityNotFoundException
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
import com.actionanand.ar.dropboxsync.ManualBackupPasswordManager
import com.actionanand.ar.dropboxsync.compose.ManualBackupControls
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

@Composable
internal fun ManualNotesBackups(notes: NotesAdapter, manager: ManualBackupPasswordManager) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    var savingTo by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    var ready by remember { mutableStateOf<ByteArray?>(null) }
    var saved by remember { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) {
        onDispose { ready?.fill(0); picking?.cancel(); savingTo?.cancel() }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picking?.complete(it) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        savingTo?.complete(uri)
    }
    fun startSave() {
        val bytes = ready ?: return
        if (savingTo != null) return
        val selection = CompletableDeferred<Uri?>()
        savingTo = selection
        message = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                save.launch("Notes.backup")
                val uri = selection.await() ?: return@launch
                if (ready !== bytes) return@launch
                val export = bytes.copyOf()
                try {
                    writeManualDocument(export) { context.contentResolver.openOutputStream(uri) }
                } finally { export.fill(0) }
                if (ready === bytes) {
                    saved = uri
                    bytes.fill(0)
                    ready = null
                    message = context.getString(R.string.sample_manual_saved)
                }
            } catch (_: IOException) {
                message = context.getString(R.string.sample_manual_write_failed)
            } catch (_: SecurityException) {
                message = context.getString(R.string.sample_manual_write_failed)
            } catch (_: ActivityNotFoundException) {
                message = context.getString(R.string.sample_manual_write_failed)
            } finally {
                if (savingTo === selection) savingTo = null
            }
        }
    }
    ManualBackupControls(
        manager = manager,
        createPayload = { notes.encode(notes.snapshot()) },
        onBackupReady = { bytes ->
            ready?.fill(0)
            ready = bytes
            saved = null
            message = null
        },
        readBackup = {
            previewJob?.cancel()
            preview = null
            message = null
            val selection = CompletableDeferred<Uri?>()
            picking = selection
            try {
                open.launch(arrayOf("*/*"))
                selection.await()?.let { uri ->
                    readManualDocument(manager.config.maxStoredBytes) { context.contentResolver.openInputStream(uri) }
                }
            } finally { if (picking === selection) picking = null }
        },
        onRestoreDecoded = { bytes ->
            val incoming = try { notes.decode(bytes).also(notes::validate) }
                catch (_: org.json.JSONException) { message = context.getString(R.string.sample_manual_invalid_notes); null }
                catch (_: IllegalArgumentException) { message = context.getString(R.string.sample_manual_invalid_notes); null }
                finally { bytes.fill(0) }
            if (incoming != null) previewJob = scope.launch {
                preview = notes.fingerprint(notes.snapshot()) to incoming
            }
        },
    )
    if (ready != null) {
        Text(stringResource(R.string.sample_manual_ready))
        TextButton(::startSave, enabled = savingTo == null) { Text(stringResource(R.string.sample_manual_save)) }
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
                                notes.applyRestore(incoming, RestoreMode.REPLACE, RestoreGuard { check(it == fingerprint) })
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

internal suspend fun readManualDocument(maxStoredBytes: Long, open: () -> InputStream?): ByteArray {
    var result: ByteArray? = null
    try {
        return withContext(Dispatchers.IO) {
            val output = object : ByteArrayOutputStream() {
                override fun close() { buf.fill(0) }
            }
            val buffer = ByteArray(16 * 1024)
            try {
                output.use {
                    // Read one byte beyond the bound so the library can report TOO_LARGE.
                    val limit = maxStoredBytes + 1
                    (open() ?: throw IOException()).use { input ->
                        while (output.size() < limit) {
                            ensureActive()
                            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - output.size()).toInt())
                            if (count < 0) break
                            if (count == 0) throw IOException("Backup document made no read progress")
                            output.write(buffer, 0, count)
                        }
                    }
                    ensureActive()
                    output.toByteArray().also { result = it }
                }
            } finally { buffer.fill(0) }
        }
    } catch (cancelled: CancellationException) {
        result?.fill(0)
        throw cancelled
    }
}

internal suspend fun writeManualDocument(bytes: ByteArray, open: () -> OutputStream?) =
    withContext(Dispatchers.IO) {
        (open() ?: throw IOException()).use { output ->
            var written = 0
            while (written < bytes.size) {
                ensureActive()
                val count = minOf(16 * 1024, bytes.size - written)
                output.write(bytes, written, count)
                written += count
            }
        }
        ensureActive()
    }
