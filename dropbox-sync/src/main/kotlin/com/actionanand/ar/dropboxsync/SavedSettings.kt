package com.actionanand.ar.dropboxsync

import org.json.JSONObject

internal data class SavedSettings(
    val enabled: Boolean,
    val schedule: BackupSchedule,
    val selectedAt: Long = System.currentTimeMillis(),
    val window: Long = 0,
    val retryAt: Long = 0,
    val retryAccount: String? = null,
)

internal fun SavedSettings.providerRetryAt(account: String): Long =
    if (retryAccount == null || retryAccount == account) retryAt else 0

internal fun SavedSettings.withProviderDelay(account: String, receivedAt: Long, delayMillis: Long): SavedSettings {
    val delay = delayMillis.coerceAtLeast(1_000L)
    val deadline = if (receivedAt > Long.MAX_VALUE - delay) Long.MAX_VALUE else receivedAt + delay
    return copy(retryAt = maxOf(providerRetryAt(account), deadline), retryAccount = account)
}

internal fun DeviceStore.readSettings(): SavedSettings? {
    val saved = read("settings") ?: return null
    return try {
        SavedSettings(saved.getBoolean("enabled"), saved.getJSONObject("schedule").schedule(),
            saved.getLong("selectedAt"), saved.getLong("window"), saved.getLong("retryAt"),
            if (saved.isNull("retryAccount")) null else saved.getString("retryAccount"))
    } catch (_: Exception) {
        throw SyncException(SyncError.STORAGE)
    }
}

internal fun DeviceStore.writeSettings(value: SavedSettings) = write("settings", JSONObject()
    .put("enabled", value.enabled).put("schedule", value.schedule.json()).put("selectedAt", value.selectedAt)
    .put("window", value.window).put("retryAt", value.retryAt).put("retryAccount", value.retryAccount))
