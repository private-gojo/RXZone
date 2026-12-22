package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class HotspotListenerCredentialsPolicyTest {
    private val credentials = HotspotProxyCredentials("rx-user", "rx-pass")

    @Test
    fun resolvesAllSelectedProtocolAndAuthenticationCombinations() {
        for (httpEnabled in listOf(false, true)) {
            for (socksEnabled in listOf(false, true)) {
                for (httpRequirePassword in listOf(false, true)) {
                    for (socksRequirePassword in listOf(false, true)) {
                        if (!httpEnabled && !socksEnabled) {
                            assertThrows(IllegalArgumentException::class.java) {
                                HotspotListenerCredentialsPolicy.resolve(true, credentials, httpEnabled, socksEnabled, httpRequirePassword, socksRequirePassword)
                            }
                        } else {
                            val needsCredentials = (httpEnabled && httpRequirePassword) || (socksEnabled && socksRequirePassword)
                            val resolved = HotspotListenerCredentialsPolicy.resolve(
                                sessionActive = true,
                                sessionCredentials = if (needsCredentials) credentials else null,
                                httpEnabled = httpEnabled,
                                socksEnabled = socksEnabled,
                                httpRequirePassword = httpRequirePassword,
                                socksRequirePassword = socksRequirePassword,
                            )
                            assertEquals(if (httpEnabled && httpRequirePassword) credentials else null, resolved.http)
                            assertEquals(if (socksEnabled && socksRequirePassword) credentials else null, resolved.socks)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun missingCredentialsFailClosedWhenEitherSelectedProtocolRequiresPassword() {
        assertThrows(IllegalArgumentException::class.java) { HotspotListenerCredentialsPolicy.resolve(true, null, true, false, true, false) }
        assertThrows(IllegalArgumentException::class.java) { HotspotListenerCredentialsPolicy.resolve(true, null, false, true, false, true) }
        assertThrows(IllegalArgumentException::class.java) { HotspotListenerCredentialsPolicy.resolve(true, null, true, true, true, true) }
    }

    @Test
    fun noAuthenticationDoesNotRequireUnusedCredentials() {
        val resolved = HotspotListenerCredentialsPolicy.resolve(true, null, true, true, false, false)
        assertNull(resolved.http)
        assertNull(resolved.socks)
    }

    @Test
    fun noActiveSessionAlwaysRejectsStartEvenWithoutPassword() {
        assertThrows(IllegalArgumentException::class.java) { HotspotListenerCredentialsPolicy.resolve(false, null, true, false, false, false) }
    }

    @Test
    fun noSelectedProtocolAlwaysRejectsStart() {
        assertThrows(IllegalArgumentException::class.java) { HotspotListenerCredentialsPolicy.resolve(true, credentials, false, false, false, false) }
    }

    @Test
    fun sharedSessionCredentialsAreUsedOnlyByProtocolsThatRequireThem() {
        val resolved = HotspotListenerCredentialsPolicy.resolve(true, credentials, true, true, true, false)
        assertSame(credentials, resolved.http)
        assertNull(resolved.socks)
    }

    @Test
    fun rollbackCredentialResolutionUsesTheSameFailClosedPolicy() {
        assertThrows(IllegalArgumentException::class.java) { HotspotListenerCredentialsPolicy.resolve(true, null, true, true, true, true) }
        val resolved = HotspotListenerCredentialsPolicy.resolve(true, credentials, true, true, true, true)
        assertEquals(credentials, resolved.http)
        assertEquals(credentials, resolved.socks)
    }
}

class HotspotSocks5ProxyServerTest {
    private val credentials = HotspotProxyCredentials("rx-user", "rx-pass")

    @Test
    fun noAuthMethodDoesNotRecordAuthenticationFailures() {
        val ip = "192.0.2.31"
        HotspotAuthThrottle.shared.clear()
        val authenticated = HotspotSocks5ProxyServer(clientCredentials = credentials)
        repeat(4) {
            assertEquals(false, authenticated.negotiateClient(ByteArrayInputStream(byteArrayOf(5, 1, 2, 1, 1, 120, 1, 120)), ByteArrayOutputStream(), ip))
        }
        val output = ByteArrayOutputStream()
        assertEquals(true, HotspotSocks5ProxyServer().negotiateClient(ByteArrayInputStream(byteArrayOf(5, 1, 0)), output, ip))
        assertEquals(listOf<Byte>(5, 0), output.toByteArray().toList())
        assertEquals(false, authenticated.negotiateClient(ByteArrayInputStream(byteArrayOf(5, 1, 2, 1, 1, 120, 1, 120)), ByteArrayOutputStream(), ip))
        assertEquals(true, HotspotAuthThrottle.shared.isBlocked(ip))
    }

    @Test
    fun validSocksCredentialsClearTheClientBlockAfterFiveFailures() {
        val ip = "192.0.2.32"
        HotspotAuthThrottle.shared.clear()
        val authenticated = HotspotSocks5ProxyServer(clientCredentials = credentials)
        fun handshake(user: String, pass: String): ByteArray {
            val u = user.toByteArray()
            val p = pass.toByteArray()
            return byteArrayOf(5, 1, 2, 1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p
        }
        repeat(5) {
            assertEquals(false, authenticated.negotiateClient(ByteArrayInputStream(handshake("rx-user", "wrong")), ByteArrayOutputStream(), ip))
        }
        assertEquals(true, HotspotAuthThrottle.shared.isBlocked(ip))
        assertEquals(true, authenticated.negotiateClient(ByteArrayInputStream(handshake("rx-user", "rx-pass")), ByteArrayOutputStream(), ip))
        assertEquals(false, HotspotAuthThrottle.shared.isBlocked(ip))
    }
}
