package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class HotspotBackendRegistryTest {
    @Test
    fun resolvesUpstreamDynamicallyAcrossRegistrationChanges() {
        var upstream: HotspotUpstream? = null
        val registration = HotspotBackendRegistry.register("test-core", HotspotBackend { upstream })
        try {
            assertNull(HotspotBackendRegistry.getUpstream())
            upstream = HotspotUpstream("127.0.0.1", 10809)
            assertEquals(upstream, HotspotBackendRegistry.getUpstream())
            HotspotBackendRegistry.unregister(registration)
            assertNull(HotspotBackendRegistry.getUpstream())
        } finally {
            HotspotBackendRegistry.unregister(registration)
        }
    }

    @Test
    fun staleRegistrationCannotUnregisterReplacementBackend() {
        val oldRegistration = HotspotBackendRegistry.register(
            "old-core", HotspotBackend { HotspotUpstream("127.0.0.1", 10001) }
        )
        val newRegistration = HotspotBackendRegistry.register(
            "new-core", HotspotBackend { HotspotUpstream("127.0.0.1", 10002) }
        )
        try {
            HotspotBackendRegistry.unregister(oldRegistration)
            assertEquals("new-core", HotspotBackendRegistry.activeCoreId())
            assertEquals(10002, HotspotBackendRegistry.getUpstream()?.port)
        } finally {
            HotspotBackendRegistry.unregister(newRegistration)
            HotspotBackendRegistry.unregister(oldRegistration)
        }
    }
}
