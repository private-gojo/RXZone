package dev.rxzone.one.hotspot

/**
 * SOCKS5 endpoint exposed by the currently active tunnel core.
 *
 * Optional credentials preserve compatibility with cores whose local SOCKS
 * inbound requires authentication.
 */
data class HotspotUpstream(
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
) {
    init {
        require(host.isNotBlank()) { "Upstream host must not be blank." }
        require(port in 1..65535) { "Upstream port must be between 1 and 65535." }
        require((username == null) == (password == null)) {
            "Upstream SOCKS5 username and password must be provided together."
        }
    }
}

/** Supplies the active core's local SOCKS5 endpoint, or null when unavailable. */
fun interface HotspotBackend {
    fun getUpstream(): HotspotUpstream?
}

/**
 * Holds the single active tunnel backend.
 *
 * Registration tokens prevent a late stop callback from unregistering a newer
 * backend registration. The lock also serializes upstream acquisition with
 * unregister operations.
 */
object HotspotBackendRegistry {
    class Registration internal constructor(
        internal val coreId: String,
        internal val generation: Long,
    )

    private data class Entry(
        val registration: Registration,
        val backend: HotspotBackend,
    )

    private val lock = Any()
    private var generation = 0L
    private var active: Entry? = null

    fun register(coreId: String, backend: HotspotBackend): Registration {
        require(coreId.isNotBlank()) { "Core ID must not be blank." }
        return synchronized(lock) {
            generation += 1
            val registration = Registration(coreId, generation)
            active = Entry(registration, backend)
            registration
        }
    }

    fun unregister(registration: Registration) {
        synchronized(lock) {
            if (active?.registration === registration) {
                active = null
            }
        }
    }

    /** Resolves the upstream dynamically; an unavailable backend is never cached. */
    fun getUpstream(): HotspotUpstream? = synchronized(lock) {
        runCatching { active?.backend?.getUpstream() }.getOrNull()
    }

    /**
     * Acquires an upstream while holding the registry lock. Handlers can use
     * this for the short upstream socket-connect operation so unregister()
     * cannot complete while a new connection is being established.
     */
    fun <T> withUpstream(block: (HotspotUpstream) -> T): T? = synchronized(lock) {
        val upstream = runCatching { active?.backend?.getUpstream() }.getOrNull()
            ?: return@synchronized null
        block(upstream)
    }

    fun activeCoreId(): String? = synchronized(lock) { active?.registration?.coreId }
}
