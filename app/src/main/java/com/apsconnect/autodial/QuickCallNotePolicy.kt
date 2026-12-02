package com.apsconnect.autodial

internal object QuickCallNotePolicy {
    private const val START_TOLERANCE_MS = 5_000L

    data class Call(val phone: String, val createdAt: Long, val direction: String?)
    data class Row(val eventId: String, val phone: String, val startedAt: Long, val direction: String, val durationSeconds: Int)

    fun phone(raw: String?): String? {
        if (raw == null || !raw.matches(Regex("[+0-9 ()-]+"))) return null
        val digits = raw.filter { it in '0'..'9' }
        return when {
            digits.length == 10 -> "91$digits"
            digits.length == 11 && digits.startsWith("0") -> "91" + digits.drop(1)
            digits.length == 12 && digits.startsWith("91") -> digits
            else -> null
        }
    }

    fun match(call: Call, rows: List<Row>): Row? = rows.singleOrNull { row ->
        row.phone == call.phone && row.durationSeconds > 0 &&
            (call.direction == null || row.direction == call.direction) &&
            kotlin.math.abs(row.startedAt - call.createdAt) <= START_TOLERANCE_MS
    }
}
