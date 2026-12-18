package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class VpnHotspotSharingManagerTest {

    @Test
    fun `accepts non-root port boundaries`() {
        assertNull(VpnHotspotSharingManager.validatePorts(1024, 65535))
    }

    @Test
    fun `rejects privileged ports`() {
        assertNotNull(VpnHotspotSharingManager.validatePorts(1023, 10833))
        assertNotNull(VpnHotspotSharingManager.validatePorts(10822, 1023))
    }

    @Test
    fun `rejects ports above maximum`() {
        assertNotNull(VpnHotspotSharingManager.validatePorts(65536, 10833))
        assertNotNull(VpnHotspotSharingManager.validatePorts(10822, 65536))
    }

    @Test
    fun `requires different HTTP and SOCKS5 ports`() {
        assertNotNull(VpnHotspotSharingManager.validatePorts(10822, 10822))
    }
}
