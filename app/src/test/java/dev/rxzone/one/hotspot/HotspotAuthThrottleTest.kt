package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HotspotAuthThrottleTest {
    @Test
    fun blocksAfterFiveFailuresAndExpiresAfterSixtySeconds() {
        var now = 1_000L
        val throttle = HotspotAuthThrottle(clockMs = { now })
        repeat(4) { throttle.recordFailure("192.0.2.10") }
        assertFalse(throttle.isBlocked("192.0.2.10"))
        throttle.recordFailure("192.0.2.10")
        assertTrue(throttle.isBlocked("192.0.2.10"))
        now += 59_999L
        assertTrue(throttle.isBlocked("192.0.2.10"))
        now += 1L
        assertFalse(throttle.isBlocked("192.0.2.10"))
    }

    @Test
    fun successfulAuthenticationClearsFailureHistory() {
        val throttle = HotspotAuthThrottle(clockMs = { 1_000L })
        repeat(4) { throttle.recordFailure("192.0.2.11") }
        throttle.recordSuccess("192.0.2.11")
        repeat(4) { throttle.recordFailure("192.0.2.11") }
        assertFalse(throttle.isBlocked("192.0.2.11"))
    }
}
