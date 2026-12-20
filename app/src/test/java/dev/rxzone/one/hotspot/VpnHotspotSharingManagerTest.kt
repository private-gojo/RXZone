package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class VpnHotspotSharingManagerTest {

    @Test
    fun rejectsColonInHttpUsernameOnly() {
        assertEquals("HTTP username can't contain ':'.", VpnHotspotSharingManager.saveHttpCredentials("user:name", "password"))
    }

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

    @Test
    fun `reuses generated Wi-Fi Direct passphrase across consecutive calls`() {
        var savedSecret: String? = null
        var legacyValue: String? = null
        var generationCount = 0
        val generated = "RXZone-12345678"

        fun resolve(): String = VpnHotspotSharingManager.resolveWifiDirectPassphrase(
            storedSecret = savedSecret,
            legacyValue = legacyValue,
            generate = {
                generationCount++
                generated
            },
            save = {
                savedSecret = it
                legacyValue = null
            },
        )

        val first = resolve()
        val second = resolve()
        val third = resolve()

        assertEquals(generated, first)
        assertEquals(first, second)
        assertEquals(second, third)
        assertEquals(1, generationCount)
    }

    @Test
    fun `migrates legacy plaintext returned by secret store before reuse`() {
        var savedValue: String? = null
        val legacy = "legacy-wifi-password"

        val resolved = VpnHotspotSharingManager.resolveWifiDirectPassphrase(
            storedSecret = legacy,
            legacyValue = legacy,
            generate = { error("Must not generate when a stored secret exists.") },
            save = { savedValue = it },
        )

        assertEquals(legacy, resolved)
        assertEquals(legacy, savedValue)
    }
}
