package com.apsconnect.autodial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuickCallNotePolicyTest {
    private val call = QuickCallNotePolicy.Call("919812345678", 10_000L, "incoming")
    private val matched = QuickCallNotePolicy.Row("17-10000", call.phone, 10_000L, "incoming", 12)

    @Test fun numberNormalizationRejectsUnknownAndMalformed() {
        assertEquals("919812345678", QuickCallNotePolicy.phone("+91 98123-45678"))
        assertEquals("919812345678", QuickCallNotePolicy.phone("09812345678"))
        assertNull(QuickCallNotePolicy.phone("private"))
        assertNull(QuickCallNotePolicy.phone("+1 234 567 8900"))
    }

    @Test fun callLogIdRequiresMatchingNumberStartDirectionAndTalkTime() {
        val rows = listOf(matched.copy(eventId = "18-10000", direction = "outgoing"),
            matched.copy(eventId = "19-10000", durationSeconds = 0),
            matched.copy(eventId = "20-10000", startedAt = 4_999L),
            matched.copy(eventId = "21-10000", phone = "919999999999"), matched)
        assertEquals(matched, QuickCallNotePolicy.match(call, rows))
        assertNull(QuickCallNotePolicy.match(call, rows.dropLast(1)))
    }

    @Test fun ambiguousCandidatesAreNeverAssigned() {
        assertNull(QuickCallNotePolicy.match(call, listOf(matched, matched.copy(eventId = "18-10001", startedAt = 10_001L))))
        assertEquals(matched, QuickCallNotePolicy.match(call.copy(direction = null), listOf(matched)))
    }
}
