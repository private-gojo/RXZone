package dev.rxzone.one.hotspot

internal class HotspotAuthThrottle(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxFailures: Int = 5,
    private val windowMs: Long = 60_000L,
    private val blockMs: Long = 60_000L,
    private val maxEntries: Int = 256,
) {
    private data class Entry(
        var windowStartedAt: Long,
        var failures: Int,
        var blockedUntil: Long,
        var lastTouchedAt: Long,
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun isBlocked(remoteIp: String): Boolean {
        val now = clockMs()
        cleanup(now)
        val entry = entries[remoteIp] ?: return false
        entry.lastTouchedAt = now
        if (entry.blockedUntil > now) return true
        if (entry.blockedUntil != 0L) entries.remove(remoteIp)
        return false
    }

    @Synchronized
    fun recordFailure(remoteIp: String) {
        val now = clockMs()
        cleanup(now)
        val current = entries[remoteIp]
        val entry = if (current == null || now - current.windowStartedAt >= windowMs) {
            Entry(now, 0, 0L, now).also {
                if (current == null) makeRoom()
                entries[remoteIp] = it
            }
        } else current
        if (entry.blockedUntil > now) return
        entry.failures++
        entry.lastTouchedAt = now
        if (entry.failures >= maxFailures) entry.blockedUntil = now + blockMs
    }

    @Synchronized
    fun recordSuccess(remoteIp: String) {
        entries.remove(remoteIp)
    }

    @Synchronized
    internal fun clear() {
        entries.clear()
    }

    private fun cleanup(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.blockedUntil <= now && now - entry.lastTouchedAt >= windowMs) iterator.remove()
        }
    }

    private fun makeRoom() {
        while (entries.size >= maxEntries.coerceAtLeast(1)) {
            val oldest = entries.entries.minByOrNull { it.value.lastTouchedAt } ?: return
            entries.remove(oldest.key)
        }
    }

    companion object {
        val shared = HotspotAuthThrottle()
    }
}
