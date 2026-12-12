package com.actionanand.ar.dropboxsync

/** A complete provider listing, with repeated cursors and inconsistent identities rejected. */
class BackupListing {
    private val entries = LinkedHashMap<String, BackupFile>()
    private val paths = HashMap<String, String>()
    private val cursors = HashSet<String>()

    fun add(file: BackupFile) {
        val previous = entries.putIfAbsent(file.id, file)
        val id = paths.putIfAbsent(file.path.lowercase(java.util.Locale.ROOT), file.id)
        if ((previous != null && previous != file) || (id != null && id != file.id))
            throw SyncException(SyncError.REMOTE_CHANGED)
    }

    fun next(cursor: String): String {
        if (!cursors.add(cursor)) throw SyncException(SyncError.PROVIDER)
        return cursor
    }

    fun files(): List<BackupFile> = entries.values.toList()
}
