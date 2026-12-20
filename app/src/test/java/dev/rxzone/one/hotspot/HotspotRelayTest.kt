package dev.rxzone.one.hotspot

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HotspotRelayTest {
    @Test
    fun `downlink remains active while uplink direction is idle`() {
        val clientPair = socketPair()
        val upstreamPair = socketPair()
        val relay = Thread {
            HotspotRelay.relayBidirectional(clientPair.first, upstreamPair.first, 700, 50, "test-relay")
        }.apply { isDaemon = true; start() }

        try {
            val payload = "downlink-data".toByteArray()
            upstreamPair.second.getOutputStream().write(payload)
            upstreamPair.second.getOutputStream().flush()
            val received = ByteArray(payload.size)
            var offset = 0
            while (offset < received.size) {
                val count = clientPair.second.getInputStream().read(received, offset, received.size - offset)
                if (count < 0) break
                offset += count
            }
            assertArrayEquals(payload, received)
            assertTrue(relay.isAlive, "Relay must remain open while the opposite direction is active.")
        } finally {
            clientPair.second.close()
            upstreamPair.second.close()
            clientPair.first.close()
            upstreamPair.first.close()
        }
    }

    @Test
    fun `relay closes both sockets after shared idle timeout`() {
        val clientPair = socketPair()
        val upstreamPair = socketPair()
        val relay = Thread {
            HotspotRelay.relayBidirectional(clientPair.first, upstreamPair.first, 150, 30, "test-idle")
        }.apply { isDaemon = true; start() }

        relay.join(TimeUnit.SECONDS.toMillis(2))

        assertTrue(!relay.isAlive, "Relay should exit after neither direction has activity.")
        assertTrue(clientPair.first.isClosed)
        assertTrue(upstreamPair.first.isClosed)
        clientPair.second.close()
        upstreamPair.second.close()
    }

    private fun socketPair(): Pair<Socket, Socket> {
        ServerSocket(0).use { listener ->
            val client = Socket("127.0.0.1", listener.localPort)
            val server = listener.accept()
            return client to server
        }
    }
}
