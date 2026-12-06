package com.actionanand.ar.dropboxsync

import org.json.JSONObject

internal data class SavedSettings(
    val enabled: Boolean,
    val schedule: BackupSchedule,
    val selectedAt: Long = System.currentTimeMillis(),
    val window: Long = 0,
    val retryAt: Long = 0,
)

internal fun DeviceStore.readSettings(): SavedSettings? {
    val saved = read("settings") ?: return null
    return try {
        SavedSettings(saved.getBoolean("enabled"), saved.getJSONObject("schedule").schedule(),
            saved.getLong("selectedAt"), saved.getLong("window"), saved.getLong("retryAt"))
    } catch (_: Exception) {
        throw SyncException(SyncError.STORAGE)
    }
}

internal fun DeviceStore.writeSettings(value: SavedSettings) = write("settings", JSONObject()
    .put("enabled", value.enabled).put("schedule", value.schedule.json()).put("selectedAt", value.selectedAt)
    .put("window", value.window).put("retryAt", value.retryAt))
