package com.actionanand.ar.dropboxsync

import java.io.File
import java.io.RandomAccessFile

internal data class UploadCheckpoint(val session: String = "", val offset: Long = 0)

internal sealed interface AppendResult {
    data object Accepted : AppendResult
    data object Expired : AppendResult
    data class IncorrectOffset(val offset: Long) : AppendResult
}

/** Every confirmed offset is persisted before the next append. The supplied file is immutable. */
internal fun transferUploadSession(
    file: File,
    size: Long,
    initial: UploadCheckpoint,
    start: () -> String,
    append: (UploadCheckpoint, ByteArray, Int) -> AppendResult,
    persist: (UploadCheckpoint) -> Unit,
    progress: (Long) -> Unit,
    checkpoint: () -> Unit,
): UploadCheckpoint {
    if (initial.offset !in 0..size || (initial.session.isEmpty() && initial.offset != 0L))
        throw SyncException(SyncError.STORAGE)
    fun openSession(): UploadCheckpoint {
        checkpoint()
        val session = start()
        if (session.isBlank()) throw SyncException(SyncError.PROVIDER)
        return UploadCheckpoint(session).also(persist)
    }
    var current = if (initial.session.isEmpty()) openSession() else initial
    var restarted = false
    val buffer = ByteArray(8 * 1024 * 1024)
    progress(current.offset)
    RandomAccessFile(file, "r").use { input ->
        while (current.offset < size) {
            checkpoint()
            input.seek(current.offset)
            val count = minOf(buffer.size.toLong(), size - current.offset).toInt()
            input.readFully(buffer, 0, count)
            val next = current.offset + count
            when (val result = append(current, buffer, count)) {
                AppendResult.Accepted -> Unit
                AppendResult.Expired -> {
                    if (restarted) throw SyncException(SyncError.PENDING_UPLOAD)
                    restarted = true
                    current = openSession()
                    progress(0)
                    continue
                }
                is AppendResult.IncorrectOffset -> {
                    if (result.offset != next) throw SyncException(SyncError.PENDING_UPLOAD)
                }
            }
            current = current.copy(offset = next)
            persist(current)
            progress(current.offset)
        }
    }
    return current
}
