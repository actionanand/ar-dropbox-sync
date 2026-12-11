package com.actionanand.ar.dropboxsync

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class PreparedSnapshotInfo(
    val id: String,
    val sourceRevision: String,
    val createdAtMillis: Long,
    val format: String,
    val bytes: Long,
    val contentHash: String,
)

data class PreparedSnapshotStatus(val latestSourceRevision: String?, val staged: PreparedSnapshotInfo?) {
    val isStale: Boolean get() = staged != null && latestSourceRevision != staged.sourceRevision
}

/** Private native handoff for a host adapter that can run without an Activity or a WebView. */
class PreparedSnapshotStore(context: Context, namespace: String) {
    private val directory = File(context.noBackupFilesDir, "ar-prepared/" + sha256(namespace))
    private val manifest = AtomicFile(File(directory, "manifest"))

    init { require(namespace.isNotBlank() && namespace.length <= 512) }

    suspend fun status(): PreparedSnapshotStatus = access { record().status() }

    /** The host must call this when its source changes, even if a new export is not available yet. */
    suspend fun markSourceRevision(revision: String) = access {
        requireLabel(revision)
        save(record().put("latest", revision))
    }

    /** The caller owns [input]. A completed, fsynced file is published by an atomic manifest update. */
    suspend fun stage(revision: String, format: String, input: InputStream): PreparedSnapshotInfo = access {
        requireLabel(revision)
        requireLabel(format)
        val current = record()
        val previous = current.status()
        if (previous.latestSourceRevision != null && previous.latestSourceRevision != revision)
            throw SyncException(SyncError.LOCAL_CHANGED)
        val id = UUID.randomUUID().toString()
        val destination = dataFile(id)
        var publishing = false
        try {
            destination.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count == -1) break
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
            val info = PreparedSnapshotInfo(id, revision, System.currentTimeMillis(), format,
                destination.length(), destination.inputStream().use { DropboxContentHash.of(it) { ensureActive() } })
            val item = JSONObject().put("id", info.id).put("revision", info.sourceRevision)
                .put("created", info.createdAtMillis).put("format", info.format).put("bytes", info.bytes)
                .put("hash", info.contentHash)
            publishing = true
            save(current.put("latest", revision).put("staged", item))
            if (record().status().staged?.id != id) throw SyncException(SyncError.STORAGE)
            previous.staged?.let { dataFile(it.id).delete() }
            info
        } finally {
            if (!publishing) destination.delete()
        }
    }

    /** Copy to a host-owned private file. Stale or corrupt stages fail before writing the destination. */
    suspend fun copyCurrentTo(destination: File): PreparedSnapshotInfo = access {
        val status = record().status()
        val stage = status.staged ?: throw SyncException(SyncError.INVALID_BACKUP)
        if (status.isStale) throw SyncException(SyncError.LOCAL_CHANGED)
        val source = dataFile(stage.id)
        if (source.length() != stage.bytes ||
            source.inputStream().use { DropboxContentHash.of(it) { ensureActive() } } != stage.contentHash)
            throw SyncException(SyncError.INVALID_BACKUP)
        if (stage.bytes > (destination.parentFile?.usableSpace ?: 0)) throw SyncException(SyncError.STORAGE)
        source.inputStream().use { input ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count == -1) break
                    output.write(buffer, 0, count)
                }
            }
        }
        stage
    }

    private fun dataFile(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(directory, "$id.snapshot")
    }

    private fun record(): JSONObject = try {
        manifest.openRead().bufferedReader().use { JSONObject(it.readText()) }
    } catch (error: java.io.FileNotFoundException) {
        if (manifest.baseFile.exists()) throw error
        JSONObject()
    }

    private fun save(record: JSONObject) {
        val output = manifest.startWrite()
        try {
            output.write(record.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
            manifest.finishWrite(output)
        } catch (error: Exception) {
            manifest.failWrite(output)
            throw error
        }
    }

    private fun JSONObject.status() = PreparedSnapshotStatus(
        optString("latest").takeIf(String::isNotEmpty),
        optJSONObject("staged")?.let {
            PreparedSnapshotInfo(it.getString("id"), it.getString("revision"), it.getLong("created"),
                it.getString("format"), it.getLong("bytes"), it.getString("hash"))
        },
    )

    private fun requireLabel(value: String) { require(value.isNotBlank() && value.length <= 512) }

    private suspend fun <R> access(action: kotlinx.coroutines.CoroutineScope.() -> R): R = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                if (!directory.isDirectory && !directory.mkdirs()) throw SyncException(SyncError.STORAGE)
                action()
            } catch (_: IOException) {
                throw SyncException(SyncError.STORAGE)
            } catch (_: org.json.JSONException) {
                throw SyncException(SyncError.STORAGE)
            }
        }
    }

    private companion object { val lock = Mutex() }
}
