package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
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

    @Test
    fun returnsServiceUnavailableWhenNoCoreUpstreamIsRegistered() {
        val port = freePort()
        HotspotHttpProxyServer().use { proxy ->
            proxy.start(java.net.InetAddress.getLoopbackAddress(), port)
            java.net.Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 3_000
                client.getOutputStream().write(
                    "GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\n\r\n"
                        .toByteArray(StandardCharsets.ISO_8859_1)
                )
                client.getOutputStream().flush()
                val status = client.getInputStream().bufferedReader(StandardCharsets.ISO_8859_1).readLine()
                assertEquals("HTTP/1.1 503 Service Unavailable", status)
            }
        }
    }

    @Test
    fun listenerCanRebindAfterCloseToChangedAddressAndPort() {
        val firstPort = freePort()
        val secondPort = freePort()
        assertFalse(firstPort == secondPort)
        val proxy = HotspotHttpProxyServer()
        try {
            proxy.start(java.net.InetAddress.getByName("127.0.0.1"), firstPort)
            java.net.Socket("127.0.0.1", firstPort).use { }
            proxy.close()
            proxy.start(java.net.InetAddress.getByName("127.0.0.2"), secondPort)
            java.net.Socket("127.0.0.2", secondPort).use { }
        } finally {
            proxy.close()
        }
    }


    @Test
    fun forwardsPlainHttpRequestToUpstreamSocket() {
        val upstreamListener = java.net.ServerSocket(0)
        val received = java.util.concurrent.atomic.AtomicReference<String>()
        val upstreamFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val upstreamThread = Thread {
            try {
                upstreamListener.accept().use { upstream ->
                    val input = upstream.getInputStream()
                    val output = upstream.getOutputStream()
                    assertEquals(5, input.read())
                    assertEquals(1, input.read())
                    assertEquals(0, input.read())
                    output.write(byteArrayOf(5, 0))
                    output.flush()

                    val head = ByteArray(4)
                    var offset = 0
                    while (offset < head.size) offset += input.read(head, offset, head.size - offset)
                    assertEquals(5, head[0].toInt())
                    assertEquals(1, head[1].toInt())
                    when (head[3].toInt()) {
                        1 -> input.readNBytes(4)
                        3 -> input.readNBytes(input.read())
                        4 -> input.readNBytes(16)
                    }
                    input.readNBytes(2)
                    output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 80))
                    output.flush()

                    val request = ByteArrayOutputStream()
                    var matched = 0
                    val terminator = byteArrayOf(13, 10, 13, 10)
                    while (matched < 4) {
                        val value = input.read()
                        if (value < 0) break
                        request.write(value)
                        matched = if (value.toByte() == terminator[matched]) matched + 1 else if (value == 13) 1 else 0
                    }
                    received.set(request.toString(StandardCharsets.ISO_8859_1))
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray(StandardCharsets.ISO_8859_1))
                    output.flush()
                }
            } catch (error: Throwable) {
                upstreamFailure.set(error)
            } finally {
                upstreamListener.close()
            }
        }.apply { isDaemon = true; start() }

        val registration = HotspotBackendRegistry.register("http-forward-test") {
            HotspotUpstream("127.0.0.1", upstreamListener.localPort)
        }
        val proxyPort = freePort()
        try {
            HotspotHttpProxyServer().use { proxy ->
                proxy.start(java.net.InetAddress.getLoopbackAddress(), proxyPort)
                java.net.Socket("127.0.0.1", proxyPort).use { client ->
                    client.soTimeout = 3_000
                    client.getOutputStream().write(
                        "GET http://example.com/resource HTTP/1.1\r\nHost: example.com\r\n\r\n"
                            .toByteArray(StandardCharsets.ISO_8859_1)
                    )
                    client.getOutputStream().flush()
                    val response = client.getInputStream().bufferedReader(StandardCharsets.ISO_8859_1).readText()
                    assertTrue(response.startsWith("HTTP/1.1 200 OK"))
                }
            }
            upstreamThread.join(3_000)
            upstreamFailure.get()?.let { throw AssertionError("Fake SOCKS5 upstream failed", it) }
            assertTrue(received.get()?.startsWith("GET /resource HTTP/1.1") == true, received.get())
        } finally {
            HotspotBackendRegistry.unregister(registration)
            runCatching { upstreamListener.close() }
        }
    }

    @Test
    fun requiresBasicCredentialsAndAcceptsValidBasicToken() {
        HotspotAuthThrottle.shared.clear()
        val credentials = HotspotProxyCredentials("rx-user", "rx-pass")
        val proxy = HotspotHttpProxyServer(
            clientCredentials = credentials,
            base64Decoder = { java.util.Base64.getDecoder().decode(it) },
        )
        val ip = "192.0.2.21"
        repeat(6) { assertFalse(proxy.authenticateClient(emptyList(), ip)) }
        assertFalse(HotspotAuthThrottle.shared.isBlocked(ip))
        assertFalse(proxy.authenticateClient(listOf("Proxy-Authorization" to "Bearer token"), ip))
        val badToken = java.util.Base64.getEncoder().encodeToString("rx-user:wrong".toByteArray())
        assertFalse(proxy.authenticateClient(listOf("Proxy-Authorization" to "Basic $badToken"), ip))
        val token = java.util.Base64.getEncoder().encodeToString("rx-user:rx-pass".toByteArray())
        assertTrue(proxy.authenticateClient(listOf("Proxy-Authorization" to "Basic $token"), ip))
        assertFalse(HotspotAuthThrottle.shared.isBlocked(ip))
    }

    @Test
    fun missingHttpCredentialsReceives407Challenge() {
        HotspotAuthThrottle.shared.clear()
        val port = freePort()
        HotspotHttpProxyServer(clientCredentials = HotspotProxyCredentials("rx-user", "rx-pass")).use { proxy ->
            proxy.start(java.net.InetAddress.getLoopbackAddress(), port)
            java.net.Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 3_000
                client.getOutputStream().write(
                    "GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
                )
                client.getOutputStream().flush()
                val response = client.getInputStream().bufferedReader(StandardCharsets.ISO_8859_1).readText()
                assertTrue(response.startsWith("HTTP/1.1 407 Proxy Authentication Required"))
                assertTrue(response.contains("Proxy-Authenticate: Basic realm=\"RXZone\", charset=\"UTF-8\""))
            }
        }
    }

    @Test
    fun validCredentialsClearTheClientBlockAfterFiveFailures() {
        HotspotAuthThrottle.shared.clear()
        val credentials = HotspotProxyCredentials("rx-user", "rx-pass")
        val proxy = HotspotHttpProxyServer(clientCredentials = credentials, base64Decoder = { java.util.Base64.getDecoder().decode(it) })
        val ip = "192.0.2.22"
        val bad = java.util.Base64.getEncoder().encodeToString("rx-user:wrong".toByteArray())
        val good = java.util.Base64.getEncoder().encodeToString("rx-user:rx-pass".toByteArray())
        repeat(5) { assertFalse(proxy.authenticateClient(listOf("Proxy-Authorization" to "Basic $bad"), ip)) }
        assertTrue(HotspotAuthThrottle.shared.isBlocked(ip))
        assertTrue(proxy.authenticateClient(listOf("Proxy-Authorization" to "Basic $good"), ip))
        assertFalse(HotspotAuthThrottle.shared.isBlocked(ip))
    }

    private fun freePort(): Int = java.net.ServerSocket(0).use { it.localPort }

}
