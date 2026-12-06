package com.actionanand.ar.dropboxsync

import android.content.Context
import androidx.work.WorkManager
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalTime
import java.util.Locale

/** Opt-in mapping for an in-place upgrade from a compatible host storage format. */
data class LegacyStorageMapping(
    val credentials: LegacyCredentialMapping,
    val settingsPreferences: String? = null,
    val ownershipPreferences: String? = null,
    val frequencyKey: String = "frequency",
    val weekdayKey: String = "weekly_day",
    val accountPrefix: String = "account.",
    val lastSuccessKey: String = "last_successful",
    val baselineKey: String = "baseline_fingerprint",
    val coveredThroughKey: String = "covered_through",
    val scheduleSinceKey: String = "schedule_since",
    val preferredTime: LocalTime? = null,
    val obsoleteWorkNames: Set<String> = emptySet(),
    val lastAttemptKey: String = "last_attempted",
    val lastRestoredKey: String = "last_restored",
)

internal fun migrateLegacyState(
    context: Context,
    store: DeviceStore,
    config: DropboxSyncConfig,
    binding: Binding,
    mapping: LegacyStorageMapping,
    defaults: SavedSettings,
): SavedSettings {
    try {
        val journal = store.journal(binding.account)
        val before = journal.read()
        val backups = mapping.ownershipPreferences?.let { name ->
            val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            // The older pending format has different reconciliation semantics. Require explicit host review.
            if (preferences.contains(binding.account + ".pending")) throw SyncException(SyncError.PENDING_UPLOAD)
            preferences.getString(binding.account, null)?.let { decodeOwnership(it, config) }
        }.orEmpty()
        val preferences = mapping.settingsPreferences?.let { context.getSharedPreferences(it, Context.MODE_PRIVATE) }
        val prefix = mapping.accountPrefix + binding.account + "."
        val last = preferences?.getLong(prefix + mapping.lastSuccessKey, 0L)?.takeIf { it > 0 }
        val baseline = preferences?.getString(prefix + mapping.baselineKey, null)
        val attempted = preferences?.getLong(prefix + mapping.lastAttemptKey, 0L)?.takeIf { it > 0 }
        val restored = preferences?.getLong(prefix + mapping.lastRestoredKey, 0L)?.takeIf { it > 0 }
        if (before == JournalState()) journal.write(JournalState(baseline, last, backups,
            lastAttemptAt = attempted, lastRestoredAt = restored))
        val frequency = preferences?.getString(mapping.frequencyKey, null)?.let { preference ->
            BackupFrequency.valueOf(preference.uppercase(Locale.ROOT))
        } ?: defaults.schedule.frequency
        val weekday = preferences?.getString(mapping.weekdayKey, null)?.let(DayOfWeek::valueOf)
            ?: defaults.schedule.weekday
        val since = preferences?.getLong(mapping.scheduleSinceKey, defaults.selectedAt) ?: defaults.selectedAt
        val done = preferences?.getLong(prefix + mapping.coveredThroughKey, 0L) ?: 0L
        val settings = defaults.copy(
            schedule = defaults.schedule.copy(frequency = frequency, weekday = weekday,
                time = mapping.preferredTime ?: defaults.schedule.time),
            selectedAt = since,
            window = done,
        )
        if (mapping.obsoleteWorkNames.isNotEmpty()) {
            val manager = WorkManager.getInstance(context)
            mapping.obsoleteWorkNames.forEach { manager.cancelUniqueWork(it).result.get() }
        }
        return settings
    } catch (error: SyncException) {
        throw error
    } catch (_: Exception) {
        throw SyncException(SyncError.STORAGE)
    }
}

private fun decodeOwnership(serialized: String, config: DropboxSyncConfig): List<BackupFile> {
    require(serialized.length <= 4 * 1024 * 1024)
    val envelope = JSONObject(serialized)
    val payload = envelope.getString("payload")
    require(envelope.getInt("version") == 1 && sha256(payload) == envelope.getString("sha256"))
    val entries = JSONArray(payload)
    require(entries.length() <= 10000)
    val directory = config.managedDirectory.lowercase(Locale.ROOT) + "/"
    val files = List(entries.length()) { index ->
        val entry = entries.getJSONObject(index)
        val file = BackupFile(entry.getString("id"), entry.getString("revision"), entry.getString("path"),
            entry.getLong("size"), entry.getString("hash"), entry.getLong("modified"))
        val name = file.path.removePrefix(directory)
        require(file.id.startsWith("id:") && file.revision.matches(Regex("[0-9a-f]{9,128}")) &&
            file.path.startsWith(directory) && '/' !in name &&
            name.startsWith(config.backupFilePrefix + "-", ignoreCase = true) &&
            name.endsWith("." + config.backupFileExtension, ignoreCase = true) &&
            file.size >= 0 && file.contentHash.matches(Regex("[0-9a-f]{64}")))
        file
    }
    require(files.distinctBy { it.id }.size == files.size)
    return files
}
