package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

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
