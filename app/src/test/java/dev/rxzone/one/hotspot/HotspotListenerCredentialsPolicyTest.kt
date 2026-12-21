package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class HotspotListenerCredentialsPolicyTest {
    private val credentials = HotspotProxyCredentials("rx-user", "rx-pass")

    @Test
    fun httpNoPasswordDoesNotAllowListenerWithoutActiveSession() {
        assertThrows(IllegalArgumentException::class.java) {
            HotspotListenerCredentialsPolicy.resolve(null, true, false, true)
        }
    }

    @Test
    fun socks5ListenerRequiresActiveSessionCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            HotspotListenerCredentialsPolicy.resolve(null, false, true, true)
        }
    }

    @Test
    fun noPasswordRemovesOnlyHttpAuthenticationAndKeepsSocksAuthentication() {
        val resolved = HotspotListenerCredentialsPolicy.resolve(credentials, true, true, true)
        assertNull(resolved.http)
        assertSame(credentials, resolved.socks)
    }

    @Test
    fun rollbackCredentialResolutionUsesTheSameFailClosedPolicy() {
        assertThrows(IllegalArgumentException::class.java) {
            HotspotListenerCredentialsPolicy.resolve(null, true, true, true)
        }
        val resolved = HotspotListenerCredentialsPolicy.resolve(credentials, true, true, false)
        assertEquals(credentials, resolved.http)
        assertEquals(credentials, resolved.socks)
    }
}
