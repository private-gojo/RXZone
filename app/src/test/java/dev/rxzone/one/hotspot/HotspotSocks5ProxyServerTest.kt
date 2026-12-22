package dev.rxzone.one.hotspot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class HotspotSocks5ProxyServerTest {
    private val credentials = HotspotProxyCredentials("rx-user", "rx-pass")

    @Test
    fun noAuthMethodDoesNotRecordAuthenticationFailures() {
        val ip = "192.0.2.34"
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

    @Test
    fun rejectsConnectWhenNoCoreUpstreamIsRegistered() {
        val port = freePort()
        HotspotSocks5ProxyServer().use { proxy ->
            proxy.start(java.net.InetAddress.getLoopbackAddress(), port)
            java.net.Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 3_000
                val input = client.getInputStream()
                val output = client.getOutputStream()
                output.write(byteArrayOf(5, 1, 0))
                output.flush()
                assertEquals(5, input.read())
                assertEquals(0, input.read())
                val domain = "example.org".toByteArray(Charsets.US_ASCII)
                output.write(byteArrayOf(5, 1, 0, 3, domain.size.toByte()) + domain + byteArrayOf(0, 80))
                output.flush()
                assertEquals(5, input.read())
                assertEquals(HotspotSocks5ProxyServer.REPLY_GENERAL_FAILURE, input.read())
            }
        }
    }

    @Test
    fun listenerCanRebindAfterCloseToChangedAddressAndPort() {
        val firstPort = freePort()
        val secondPort = freePort()
        assertFalse(firstPort == secondPort)
        val proxy = HotspotSocks5ProxyServer()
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
    fun udpAssociateWithUnspecifiedAddressReturnsCommandNotSupported() {
        val port = freePort()
        HotspotSocks5ProxyServer().use { proxy ->
            proxy.start(java.net.InetAddress.getLoopbackAddress(), port)
            java.net.Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 3_000
                val input = client.getInputStream()
                val output = client.getOutputStream()
                output.write(byteArrayOf(5, 1, 0))
                output.flush()
                assertEquals(5, input.read())
                assertEquals(0, input.read())

                output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                assertEquals(5, input.read())
                assertEquals(HotspotSocks5ProxyServer.REPLY_COMMAND_NOT_SUPPORTED, input.read())
            }
        }
    }


    @Test
    fun httpClientBytesAreRejectedBySocks5Listener() {
        val port = freePort()
        HotspotSocks5ProxyServer().use { proxy ->
            proxy.start(java.net.InetAddress.getLoopbackAddress(), port)
            java.net.Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 3_000
                client.getOutputStream().write(
                    "GET http://example.com/ HTTP/1.1\r\n\r\n".toByteArray(Charsets.US_ASCII)
                )
                client.getOutputStream().flush()
                assertEquals(5, client.getInputStream().read())
                assertEquals(HotspotSocks5ProxyServer.METHOD_UNACCEPTABLE, client.getInputStream().read())
            }
        }
    }

    @Test
    fun requiresUsernamePasswordMethodWhenCredentialsConfigured() {
        HotspotAuthThrottle.shared.clear()
        val proxy = HotspotSocks5ProxyServer(clientCredentials = HotspotProxyCredentials("rx-user", "rx-pass"))
        val output = java.io.ByteArrayOutputStream()
        val accepted = proxy.negotiateClient(ByteArrayInputStream(byteArrayOf(5, 1, 0)), output, "192.0.2.31")
        assertFalse(accepted)
        assertEquals(listOf(5, 0xff), output.toByteArray().map { it.toInt() and 0xff })
    }

    @Test
    fun blockedClientIsRejectedBeforeValidSocksCredentialsAreChecked() {
        HotspotAuthThrottle.shared.clear()
        val proxy = HotspotSocks5ProxyServer(clientCredentials = HotspotProxyCredentials("rx-user", "rx-pass"))
        fun packet(password: String): ByteArray {
            val user = "rx-user".toByteArray()
            val pass = password.toByteArray()
            return byteArrayOf(5, 1, 2, 1, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass
        }
        repeat(5) {
            val output = java.io.ByteArrayOutputStream()
            assertFalse(proxy.negotiateClient(ByteArrayInputStream(packet("wrong")), output, "192.0.2.33"))
        }
        assertTrue(HotspotAuthThrottle.shared.isBlocked("192.0.2.33"))
        val validOutput = java.io.ByteArrayOutputStream()
        assertFalse(proxy.negotiateClient(ByteArrayInputStream(packet("rx-pass")), validOutput, "192.0.2.33"))
        assertEquals(listOf(5, HotspotSocks5ProxyServer.METHOD_UNACCEPTABLE), validOutput.toByteArray().map { it.toInt() and 0xff })
        assertTrue(HotspotAuthThrottle.shared.isBlocked("192.0.2.33"))
    }

    @Test
    fun rejectsWrongSocksCredentialsAndAcceptsCorrectCredentials() {
        HotspotAuthThrottle.shared.clear()
        val proxy = HotspotSocks5ProxyServer(clientCredentials = HotspotProxyCredentials("rx-user", "rx-pass"))
        fun packet(password: String): ByteArray {
            val user = "rx-user".toByteArray()
            val pass = password.toByteArray()
            return byteArrayOf(5, 1, 2, 1, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass
        }
        val wrongOutput = java.io.ByteArrayOutputStream()
        assertFalse(proxy.negotiateClient(ByteArrayInputStream(packet("wrong")), wrongOutput, "192.0.2.32"))
        assertEquals(listOf(5, 2, 1, 1), wrongOutput.toByteArray().map { it.toInt() and 0xff })
        val correctOutput = java.io.ByteArrayOutputStream()
        assertTrue(proxy.negotiateClient(ByteArrayInputStream(packet("rx-pass")), correctOutput, "192.0.2.32"))
        assertEquals(listOf(5, 2, 1, 0), correctOutput.toByteArray().map { it.toInt() and 0xff })
        assertFalse(HotspotAuthThrottle.shared.isBlocked("192.0.2.32"))
    }

    private fun freePort(): Int = java.net.ServerSocket(0).use { it.localPort }

}
