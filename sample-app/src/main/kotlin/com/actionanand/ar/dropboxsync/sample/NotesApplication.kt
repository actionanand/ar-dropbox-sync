package com.actionanand.ar.dropboxsync.sample

import android.app.Application
import android.content.Context
import com.actionanand.ar.dropboxsync.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.security.MessageDigest
import java.time.LocalTime

class NotesApplication : Application() {
    lateinit var notes: NotesAdapter
        private set
    lateinit var sync: DropboxSync<List<String>>
        private set
    lateinit var manual: ManualBackupPasswordManager
        private set
    var demo: SampleRemote? = null
        private set

    override fun onCreate() {
        super.onCreate()
        notes = NotesAdapter(this)
        manual = ManualBackupPasswordManager(this, ManualBackupPasswordConfig(
            datasetNamespace = "sample-notes",
            maxStoredBytes = 2L * 1024 * 1024,
            maxDecodedBytes = 1024L * 1024,
            compressionEnabled = true,
            passwordPolicy = PasswordPolicy(minimumLength = 12, maximumLength = 64, rejectWeakPasswords = true),
            weakPasswordTerms = setOf("AR Dropbox Sync Sample"),
        ))
        if (BuildConfig.DROPBOX_APP_KEY.isEmpty()) demo = SampleRemote(this)
        val config = if (demo == null && !BuildConfig.SAMPLE_ENCRYPTION) {
            DropboxSyncConfig("AR Dropbox Sync Sample", BuildConfig.DROPBOX_APP_KEY)
        } else {
            DropboxSyncConfig(
                appName = "AR Dropbox Sync Sample",
                appKey = BuildConfig.DROPBOX_APP_KEY,
                storageNamespace = "notes",
                managedDirectory = "/sample-notes",
                backupFilePrefix = "Notes",
                retentionCount = 5,
                maxBackupBytes = 1024L * 1024,
                passwordProtectionEnabled = true,
                initialSchedule = BackupSchedule(time = LocalTime.of(2, 30)),
            )
        }
        sync = if (!config.passwordProtectionEnabled) DropboxSync.initialize(this, config, notes)
        else DropboxSync.initializeWithPasswordPolicy(this, config, notes,
            PasswordPolicy(minimumLength = 12, maximumLength = 64, rejectWeakPasswords = true),
            preferencePolicy = if (demo != null) BackupPreferencePolicy(allowSizeChanges = true, allowRetentionChanges = true)
                else BackupPreferencePolicy(), demonstrationRemote = demo)
    }
}

class NotesAdapter(context: Context, storageName: String = "sample-notes") : BackupDataAdapter<List<String>> {
    private val store = context.getSharedPreferences(storageName, Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val values = MutableStateFlow(store.getString("notes", null)?.let { decode(it.toByteArray()) }.orEmpty())
    val notes = values.asStateFlow()
    override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override suspend fun snapshot() = lock.withLock { values.value.toList() }
    override fun encode(data: List<String>) = JSONArray(data).toString().toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): List<String> {
        require(bytes.size <= 1_048_576)
        val array = JSONArray(bytes.toString(Charsets.UTF_8))
        require(array.length() <= 200)
        return List(array.length()) { array.getString(it) }
    }

    override fun validate(data: List<String>) {
        require(data.size <= 200 && data.all { it.isNotBlank() && it.length <= 240 })
    }

    override fun fingerprint(data: List<String>) = MessageDigest.getInstance("SHA-256").digest(encode(data))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    override fun isEmpty(data: List<String>) = data.isEmpty()

    override suspend fun previewRestore(current: List<String>, incoming: List<String>): RestorePreview =
        RestorePreview("Restore ${incoming.size} notes. This device has ${current.size}.",
            canMerge = (current + incoming).distinct().size <= 200)

    override suspend fun applyRestore(incoming: List<String>, mode: RestoreMode, guard: RestoreGuard): RestoreReport =
        lock.withLock {
            val current = values.value
            val next = if (mode == RestoreMode.REPLACE) incoming else (current + incoming).distinct()
            validate(next)
            guard.check(fingerprint(current))
            if (next != current) save(next)
            RestoreReport(next != current, "Restored ${next.size} notes on this device.")
        }

    suspend fun add(note: String) = lock.withLock { save(values.value + note) }
    suspend fun clear() = lock.withLock { save(emptyList()) }

    private fun save(value: List<String>) {
        validate(value)
        check(store.edit().putString("notes", encode(value).toString(Charsets.UTF_8)).commit())
        values.value = value
        changes.tryEmit(Unit)
    }
}
