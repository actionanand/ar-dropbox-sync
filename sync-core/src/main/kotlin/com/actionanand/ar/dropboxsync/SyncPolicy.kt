package com.actionanand.ar.dropboxsync

import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

object SyncPolicy {
    fun decide(
        local: String,
        remote: String?,
        baseline: String?,
        localEmpty: Boolean,
        remoteEmpty: Boolean,
        reviewRequired: Boolean,
    ): SyncDecision = when {
        remote == local || (remote == null && localEmpty) -> SyncDecision.CURRENT
        remote == null || remoteEmpty -> SyncDecision.UPLOAD
        localEmpty -> SyncDecision.RESTORE_AVAILABLE
        baseline != null && remote == baseline && !reviewRequired -> SyncDecision.UPLOAD
        else -> SyncDecision.CONFLICT
    }

    fun nextWindow(schedule: BackupSchedule, now: ZonedDateTime): ZonedDateTime? {
        val localDate = now.toLocalDate()
        val date = when (schedule.frequency) {
            BackupFrequency.DAILY -> localDate
            BackupFrequency.WEEKLY -> localDate.with(TemporalAdjusters.nextOrSame(schedule.weekday))
            else -> return null
        }
        val next = date.atTime(schedule.time).atZone(now.zone)
        if (next > now) return next
        val followingDate = if (schedule.frequency == BackupFrequency.DAILY) date.plusDays(1) else date.plusWeeks(1)
        return followingDate.atTime(schedule.time).atZone(now.zone)
    }
}

object DropboxContentHash {
    private const val CHUNK = 4 * 1024 * 1024

    fun of(bytes: ByteArray): String {
        val complete = MessageDigest.getInstance("SHA-256")
        val block = MessageDigest.getInstance("SHA-256")
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(CHUNK, bytes.size - offset)
            block.update(bytes, offset, count)
            complete.update(block.digest())
            offset += count
        }
        return complete.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
