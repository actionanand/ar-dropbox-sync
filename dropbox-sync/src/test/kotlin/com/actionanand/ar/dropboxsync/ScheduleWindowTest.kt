package com.actionanand.ar.dropboxsync

import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScheduleWindowTest {
    @Test fun dailyRecoverySelectsOnlyTheLatestElapsedWindowAcrossDaylightSaving() {
        val daily = BackupSchedule(BackupFrequency.DAILY, time = LocalTime.of(2, 30))
        val before = ZonedDateTime.parse("2026-03-08T01:00:00-05:00[America/New_York]")
        val after = ZonedDateTime.parse("2026-03-08T04:00:00-04:00[America/New_York]")
        assertEquals(ZonedDateTime.parse("2026-03-07T02:30:00-05:00[America/New_York]").millis(),
            latestScheduleWindow(daily, before))
        assertEquals(ZonedDateTime.parse("2026-03-08T03:30:00-04:00[America/New_York]").millis(),
            latestScheduleWindow(daily, after))
        assertEquals(LocalTime.of(2, 30), SyncPolicy.nextWindow(daily, after)?.toLocalTime())
    }

    @Test fun weeklyRecoverySelectsTheLatestPreferredWeekdayInTheCurrentZone() {
        val weekly = BackupSchedule(BackupFrequency.WEEKLY, time = LocalTime.of(2, 0), weekday = DayOfWeek.MONDAY)
        val now = ZonedDateTime.parse("2026-11-09T01:55:00+05:30[Asia/Kolkata]")
        assertEquals(ZonedDateTime.parse("2026-11-02T02:00:00+05:30[Asia/Kolkata]").millis(),
            latestScheduleWindow(weekly, now))
        assertEquals(now.plusMinutes(5).millis(), latestScheduleWindow(weekly, now.plusMinutes(5)))
        assertNull(latestScheduleWindow(weekly.copy(frequency = BackupFrequency.OFF), now))
        assertNull(latestScheduleWindow(weekly.copy(frequency = BackupFrequency.MANUAL), now))
    }

    private fun ZonedDateTime.millis() = toInstant().toEpochMilli()
}
