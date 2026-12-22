package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WifiDirectSnapshotReducerTest {
    @Test
    fun activeSnapshotIsNotDowngradedByAddresslessStartingRefresh() {
        val active = HotspotProviderSnapshot(HotspotProviderState.ACTIVE, ipv4Address = "192.168.49.1")
        val stale = HotspotProviderSnapshot(HotspotProviderState.STARTING)
        assertSame(active, reduceWifiDirectSnapshot(active, stale))
    }

    @Test
    fun staleCallbacksAfterStopAreRejected() {
        assertFalse(isWifiDirectSessionCallbackCurrent(7L, 8L, stopping = true))
        assertFalse(isWifiDirectSessionCallbackCurrent(8L, 8L, stopping = true))
        assertTrue(isWifiDirectSessionCallbackCurrent(8L, 8L, stopping = false))
    }

    @Test
    fun failedAndStoppedSnapshotsReplaceBusyStates() {
        val starting = HotspotProviderSnapshot(HotspotProviderState.STARTING)
        val failed = HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -11)
        val stopped = HotspotProviderSnapshot(HotspotProviderState.STOPPED)
        assertEquals(HotspotProviderState.FAILED, reduceWifiDirectSnapshot(starting, failed).state)
        assertEquals(HotspotProviderState.STOPPED, reduceWifiDirectSnapshot(starting, stopped).state)
    }

    @Test
    fun stoppingStateRejectsLateActiveCallbacks() {
        val stopping = HotspotProviderSnapshot(HotspotProviderState.STOPPING)
        val lateActive = HotspotProviderSnapshot(HotspotProviderState.ACTIVE, ipv4Address = "192.168.49.1")
        assertSame(stopping, reduceWifiDirectSnapshot(stopping, lateActive))
    }
}
