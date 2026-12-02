package com.apsconnect.autodial

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingConsentPolicyTest {
    @Test fun offlineEventFromOffPeriodCannotUploadAfterReenable() {
        val callDuringOff = 1_000L
        val reenabledAt = 2_000L
        assertFalse(RecordingConsentPolicy.canQueue(true, reenabledAt, callDuringOff))
        assertTrue(RecordingConsentPolicy.canQueue(true, reenabledAt, 2_001L))
    }

    @Test fun missingLegacyConsentTimestampFailsClosed() {
        assertFalse(RecordingConsentPolicy.canQueue(true, 0L, 3_000L))
        assertFalse(RecordingConsentPolicy.canQueue(false, 2_000L, 3_000L))
    }

    @Test fun callAtConsentBoundaryIsAllowed() {
        assertTrue(RecordingConsentPolicy.canQueue(true, 2_000L, 2_000L))
        assertFalse(RecordingConsentPolicy.canQueue(true, 2_000L, 0L))
    }
}
