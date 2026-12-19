package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class HotspotSocks5ProxyServerTest {
    private val server = HotspotSocks5ProxyServer()

    @Test
    fun parsesIpv4ConnectRequest() {
        val request = server.readRequest(
            ByteArrayInputStream(byteArrayOf(5, 1, 0, 1, 192.toByte(), 0, 2, 10, 0x01, 0xbb.toByte()))
        )
        assertEquals(1, request.command)
        assertEquals("192.0.2.10", request.host)
        assertEquals(443, request.port)
        assertEquals(1, request.addressType)
    }

    @Test
    fun parsesDomainConnectRequestWithoutLocalResolution() {
        val domain = "example.org".toByteArray(Charsets.US_ASCII)
        val packet = byteArrayOf(5, 1, 0, 3, domain.size.toByte()) + domain +
            byteArrayOf(0x01, 0xbb.toByte())
        val request = server.readRequest(ByteArrayInputStream(packet))
        assertEquals("example.org", request.host)
        assertEquals(443, request.port)
        assertEquals(3, request.addressType)
    }

    @Test
    fun parsesIpv6ConnectRequest() {
        val address = ByteArray(16).also { it[15] = 1 }
        val packet = byteArrayOf(5, 1, 0, 4) + address + byteArrayOf(0x01, 0xbb.toByte())
        val request = server.readRequest(ByteArrayInputStream(packet))
        assertEquals("0:0:0:0:0:0:0:1", request.host)
        assertEquals(443, request.port)
        assertEquals(4, request.addressType)
    }

    @Test
    fun rejectsUnsupportedAddressType() {
        assertThrows(IOException::class.java) {
            server.readRequest(ByteArrayInputStream(byteArrayOf(5, 1, 0, 2)))
        }
    }

    @Test
    fun rejectsTruncatedRequest() {
        assertThrows(IOException::class.java) {
            server.readRequest(ByteArrayInputStream(byteArrayOf(5, 1, 0, 1, 127, 0)))
        }
    }
}
