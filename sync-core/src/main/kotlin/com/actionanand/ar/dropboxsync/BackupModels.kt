package com.actionanand.ar.dropboxsync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.time.DayOfWeek
import java.time.LocalTime

data class DropboxSyncConfig(
    val appName: String,
    val appKey: String = "",
    val applicationId: String? = null,
    val enabled: Boolean = true,
    val managedDirectory: String? = null,
    val backupFilePrefix: String = "Backup",
    val backupFileExtension: String = "backup",
    /** Null or nonpositive means unlimited; one uses a stable filename. */
    val retentionCount: Int? = null,
    val retentionEnabled: Boolean = true,
    val maxBackupBytes: Long? = null,
    val passwordProtectionEnabled: Boolean = false,
    val initialSchedule: BackupSchedule = BackupSchedule(),
    val storageNamespace: String = "default",
    /** Optional host policy for new passwords only; null means no minimum length beyond nonempty. */
    val minimumPasswordLength: Int? = null,
    /** Display name of the App Folder assigned to the App Key, not an API path. */
    val appFolderName: String = appName,
    /** UI fallback when the host's primary language is not supported. */
    val defaultLanguage: DropboxLanguage = DropboxLanguage.ENGLISH,
    /** Opt in only for a dedicated app-controlled subdirectory. */
    val retentionScope: RetentionScope = RetentionScope.OWNED_ONLY,
) {
    init {
        require(appName.isNotBlank())
        require(appKey.isEmpty() || appKey.matches(Regex("[a-z0-9]{15}"))) { "Invalid Dropbox App Key" }
        require(applicationId == null || applicationId.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")))
        require(storageNamespace.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        require(appFolderName.isNotBlank() && appFolderName !in setOf(".", "..") &&
            appFolderName.none { it == '/' || it == '\\' || it.isISOControl() })
        require(dropboxDirectory.length <= 240 && (dropboxDirectory.isEmpty() ||
            dropboxDirectory.drop(1).split('/').all { it.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}")) &&
                !it.endsWith('.') })) { "Invalid Dropbox managed directory" }
        require(backupFilePrefix.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")))
        require(backupFileExtension.matches(Regex("[A-Za-z0-9]{1,16}")))
        require(retentionScope != RetentionScope.MANAGED_DIRECTORY || dropboxDirectory.isNotEmpty()) {
            "Managed-directory retention requires a dedicated non-root directory"
        }
        require(minimumPasswordLength == null || minimumPasswordLength > 0)
        require(maxBackupBytes == null || maxBackupBytes in 1024L..MAX_BYTES)
    }

    /** Dropbox uses an empty string to list the authorized root. */
    val dropboxDirectory: String get() = when (val path = managedDirectory) {
        null, "", "/" -> ""
        else -> if (path.startsWith('/')) path else "/$path"
    }
    val backupLocation: String get() = "Apps / " + appFolderName +
        dropboxDirectory.split('/').filter(String::isNotEmpty).joinToString("") { " / " + it }
    val fixedBackupName: String get() = "$backupFilePrefix.$backupFileExtension"
    val fixedBackupPath: String get() = "$dropboxDirectory/$fixedBackupName"
    val singleBackupMode: Boolean get() = effectiveRetentionCount == 1
    fun matchesBackupName(name: String): Boolean = name.equals(fixedBackupName, ignoreCase = true) ||
        (name.startsWith("$backupFilePrefix-", ignoreCase = true) &&
            name.endsWith(".$backupFileExtension", ignoreCase = true))

    /** Exact direct-child boundary; never infer managed status from a basename alone. */
    fun isManagedBackupPath(path: String): Boolean {
        val directory = path.substringBeforeLast('/', missingDelimiterValue = "")
        return path.startsWith('/') && directory.equals(dropboxDirectory, ignoreCase = true) &&
            matchesBackupName(path.substringAfterLast('/'))
    }

    val effectiveMaxBackupBytes: Long get() = maxBackupBytes ?: 20L * 1024 * 1024
    val effectiveRetentionCount: Int? get() = if (retentionEnabled) retentionCount?.takeIf { it > 0 } else null
    val callbackScheme: String? get() = appKey.takeIf(String::isNotEmpty)?.let { "db-" + it }

    companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
    }
}

/** Languages bundled with the library UI. Tags follow BCP 47. */
enum class DropboxLanguage(val tag: String, val nativeName: String) {
    ENGLISH("en", "English"),
    TAMIL("ta", "தமிழ்"),
    SANSKRIT("sa", "संस्कृतम्");

    companion object {
        fun fromTag(tag: String?): DropboxLanguage? = entries.firstOrNull {
            it.tag.equals(tag?.substringBefore('-'), ignoreCase = true)
        }
    }
}

/** A supported host language always wins; ignore any secondary device locale. */
fun DropboxSyncConfig.resolveLanguage(hostLanguageTag: String?): DropboxLanguage =
    DropboxLanguage.fromTag(hostLanguageTag) ?: defaultLanguage

enum class RetentionScope { OWNED_ONLY, MANAGED_DIRECTORY }

enum class BackupFrequency { OFF, MANUAL, DAILY, WEEKLY }
enum class BackupNetwork { CONNECTED, UNMETERED, WIFI }

data class BackupSchedule(
    val frequency: BackupFrequency = BackupFrequency.MANUAL,
    val time: LocalTime = LocalTime.of(3, 0),
    val weekday: DayOfWeek = DayOfWeek.SUNDAY,
    val network: BackupNetwork = BackupNetwork.CONNECTED,
)

interface BackupDataAdapter<T : Any> {
    val changes: Flow<Unit> get() = emptyFlow()
    suspend fun snapshot(): T
    fun encode(data: T): ByteArray
    fun decode(bytes: ByteArray): T
    fun validate(data: T)
    fun fingerprint(data: T): String
    fun isEmpty(data: T): Boolean
    suspend fun previewRestore(current: T, incoming: T): RestorePreview
    suspend fun applyRestore(incoming: T, mode: RestoreMode, guard: RestoreGuard): RestoreReport
}

fun interface RestoreGuard {
    /** Call inside the host's transaction with a fingerprint computed from its current data. */
    fun check(currentFingerprint: String)
}

data class RestorePreview(val summary: String, val details: List<String> = emptyList(), val canMerge: Boolean = false, val canReplace: Boolean = true)
data class RestoreReport(val changed: Boolean, val summary: String, val syncBaselineRecorded: Boolean? = null, val localChangesPending: Boolean = changed)
enum class RestoreMode { REPLACE, MERGE }
enum class SyncDecision { CURRENT, UPLOAD, RESTORE_AVAILABLE, CONFLICT }
enum class SyncStage { IDLE, LISTING, DOWNLOADING, UPLOADING, VERIFYING, RESTORING, RETENTION }
enum class SyncError {
    DISABLED, DISCONNECTED, MISSING_APP_KEY, CALLBACK_CONFIGURATION, AUTHORIZATION_REQUIRED,
    AUTHORIZATION_CANCELLED, STORAGE, NETWORK, RATE_LIMITED, QUOTA, PERMISSION, PROVIDER,
    REMOTE_CHANGED, LOCAL_CHANGED, INVALID_BACKUP, TOO_LARGE, PASSWORD_REQUIRED,
    INCORRECT_PASSWORD_OR_TAMPERED, UNSUPPORTED_ENCRYPTION, PASSWORD_POLICY, SETUP_REQUIRED,
    PENDING_UPLOAD, INVALID_SELECTION, CAPACITY_OR_ADAPTER, SESSION_CHANGED, BUSY, UNEXPECTED
}

sealed interface SyncResult<out T> {
    data class Success<T>(val value: T) : SyncResult<T>
    data class Failure(val error: SyncError, val retryAfterMillis: Long? = null) : SyncResult<Nothing>
}

class SyncException(val error: SyncError, val retryAfterMillis: Long? = null) : Exception(error.name)

data class BackupFile(
    val id: String,
    val revision: String,
    val path: String,
    val size: Long,
    val contentHash: String,
    val modifiedAtMillis: Long,
)

data class ChangeCheck(
    val decision: SyncDecision,
    val remote: BackupFile?,
    val conflictDetails: RestorePreview? = null,
    val conflict: ConflictTicket? = null,
)
class ConflictTicket internal constructor(
    val remote: BackupFile,
    internal val localFingerprint: String,
    internal val remoteToken: String,
)
data class BackupOutcome(val check: ChangeCheck, val uploaded: BackupFile? = null, val cleanupWarning: SyncError? = null)
class RestoreTicket internal constructor(val id: String, val file: BackupFile, val preview: RestorePreview)

/** Provider boundary for deterministic tests and host-provided demonstration transports. */
interface BackupRemote {
    suspend fun list(): List<BackupFile>
    suspend fun download(file: BackupFile, limit: Long): ByteArray
    suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile
    /** Atomic revision-conditional replacement; never use unconditional overwrite. */
    suspend fun replaceIfCurrent(file: BackupFile, bytes: ByteArray): BackupFile =
        throw SyncException(SyncError.PROVIDER)
    suspend fun deleteIfCurrent(file: BackupFile)
}
