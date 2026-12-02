package com.apsconnect.autodial

/** A call must begin during the current opt-in period, regardless of when its event is sent. */
internal object RecordingConsentPolicy {
    fun canQueue(enabled: Boolean, enabledSinceMs: Long, callStartedMs: Long): Boolean =
        enabled && enabledSinceMs > 0 && callStartedMs >= enabledSinceMs
}
