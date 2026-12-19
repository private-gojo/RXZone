package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets

class HotspotHttpProxyServerTest {
    private val server = HotspotHttpProxyServer()

    @Test
    fun parsesAbsoluteFormHttpRequestWithoutResolvingDestination() {
        val request = server.parseRequestHead(
            "GET http://example.com:8080/resource?q=rx HTTP/1.1\r\nHost: example.com:8080\r\nConnection: keep-alive\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        )
        assertEquals("GET", request.method)
        assertEquals("example.com", request.host)
        assertEquals(8080, request.port)
        assertEquals("/resource?q=rx", request.path)
        assertEquals("example.com:8080", request.hostHeader)
        assertFalse(request.isConnect)
    }

    @Test
    fun parsesConnectAuthorityWithTlsPort() {
        val request = server.parseRequestHead(
            "CONNECT example.org:443 HTTP/1.1\r\nHost: example.org:443\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        )
        assertEquals("CONNECT", request.method)
        assertEquals("example.org", request.host)
        assertEquals(443, request.port)
        assertTrue(request.isConnect)
    }

    @Test
    fun rejectsOriginFormRequests() {
        assertThrows(Exception::class.java) {
            server.parseRequestHead("GET /relative/path HTTP/1.1\r\nHost: example.org\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        }
    }

    @Test
    fun rejectsMalformedConnectPort() {
        assertThrows(Exception::class.java) {
            server.parseRequestHead("CONNECT example.org:invalid HTTP/1.1\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        }
    }
}
