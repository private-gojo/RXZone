package dev.rxzone.one.hotspot

import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal object HotspotRelay {
    fun relayBidirectional(
        client: Socket,
        upstream: Socket,
        idleTimeoutMs: Int,
        pollIntervalMs: Int,
        threadPrefix: String,
    ) {
        val completed = CountDownLatch(2)
        val lastActivity = AtomicLong(System.nanoTime())
        val idleExpired = AtomicBoolean(false)
        val idleTimeoutNanos = idleTimeoutMs.coerceAtLeast(1).toLong() * 1_000_000L
        client.soTimeout = pollIntervalMs.coerceAtLeast(1)
        upstream.soTimeout = pollIntervalMs.coerceAtLeast(1)

        fun pump(input: Socket, output: Socket) {
            try {
                val source = input.getInputStream()
                val destination = output.getOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = try {
                        source.read(buffer)
                    } catch (_: SocketTimeoutException) {
                        if (System.nanoTime() - lastActivity.get() >= idleTimeoutNanos) {
                            idleExpired.set(true)
                            runCatching { client.close() }
                            runCatching { upstream.close() }
                            break
                        }
                        continue
                    }
                    if (count < 0) break
                    lastActivity.set(System.nanoTime())
                    destination.write(buffer, 0, count)
                    destination.flush()
                    lastActivity.set(System.nanoTime())
                }
            } catch (_: IOException) {
            } finally {
                if (!idleExpired.get()) runCatching { output.shutdownOutput() }
                completed.countDown()
            }
        }

        Thread({ pump(client, upstream) }, "$threadPrefix-up").apply { isDaemon = true; start() }
        Thread({ pump(upstream, client) }, "$threadPrefix-down").apply { isDaemon = true; start() }
        completed.await()
    }
}
