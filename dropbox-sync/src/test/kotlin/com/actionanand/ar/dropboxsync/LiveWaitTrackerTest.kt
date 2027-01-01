package com.actionanand.ar.dropboxsync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveWaitTrackerTest {
    @Test fun periodicAttemptResetReleasesWaitWithoutFinishingWorkRequest() {
        val tracker = LiveWaitTracker(1)
        assertFalse(tracker.ended(0, matches = false, finished = false))
        assertFalse(tracker.ended(1, matches = true, finished = false))
        assertTrue(tracker.ended(0, matches = false, finished = false))
    }

    @Test fun newerAttemptAndCancellationRetireEvenWithoutMatchingEmission() {
        assertTrue(LiveWaitTracker(2).ended(3, matches = false, finished = false))
        assertTrue(LiveWaitTracker(2).ended(0, matches = false, finished = true))
    }
}
