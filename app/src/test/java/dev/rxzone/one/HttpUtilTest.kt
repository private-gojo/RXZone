package dev.rxzone.one

import dev.rxzone.one.dto.UrlContentRequest
import dev.rxzone.one.util.HttpUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.io.File
import java.nio.file.Files

class HttpUtilTest {

    @Test
    fun testIdnToASCII() {
        // Regular URL remains unchanged
        val regularUrl = "https://example.com/path"
        assertEquals(regularUrl, HttpUtil.toIdnUrl(regularUrl))

        // Non-ASCII URL converts to ASCII (Punycode)
        val nonAsciiUrl = "https://例子.测试/path"
        val expectedNonAscii = "https://xn--fsqu00a.xn--0zwm56d/path"
        assertEquals(expectedNonAscii, HttpUtil.toIdnUrl(nonAsciiUrl))

        // Mixed URL only converts the host part
        val mixedUrl = "https://例子.com/测试"
        val expectedMixed = "https://xn--fsqu00a.com/测试"
        assertEquals(expectedMixed, HttpUtil.toIdnUrl(mixedUrl))

        // URL with Basic Authentication using regular domain
        val basicAuthUrl = "https://user:password@example.com/path"
        assertEquals(basicAuthUrl, HttpUtil.toIdnUrl(basicAuthUrl))

        // URL with Basic Authentication using non-ASCII domain
        val basicAuthNonAscii = "https://user:password@例子.测试/path"
        val expectedBasicAuthNonAscii = "https://user:password@xn--fsqu00a.xn--0zwm56d/path"
        assertEquals(expectedBasicAuthNonAscii, HttpUtil.toIdnUrl(basicAuthNonAscii))

        // URL with non-ASCII username and password
        val nonAsciiAuth = "https://用户:密码@example.com/path"
        // Basic auth credentials should remain unchanged as they're percent-encoded separately
        assertEquals(nonAsciiAuth, HttpUtil.toIdnUrl(nonAsciiAuth))
    }


    @Test
    fun downloadToFileReportsProgressWhenContentLengthIsKnown() {
        val payload = ByteArray(32768) { (it % 251).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var acceptEncoding: String? = null
        server.createContext("/known") { exchange ->
            acceptEncoding = exchange.requestHeaders.getFirst("Accept-Encoding")
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        val dir = Files.createTempDirectory("rxzone-http-progress-").toFile()
        try {
            val target = File(dir, "known.bin")
            val updates = mutableListOf<Pair<Long, Long?>>()
            val success = HttpUtil.downloadToFile(UrlContentRequest(url = "http://127.0.0.1:${server.address.port}/known", timeout = 5000, httpPort = 0), target) { read, total -> updates += read to total }
            assertEquals(true, success)
            assertEquals("identity", acceptEncoding)
            assertEquals(payload.toList(), target.readBytes().toList())
            assertEquals(payload.size.toLong(), updates.last().first)
            assertEquals(payload.size.toLong(), updates.last().second)
        } finally { server.stop(0); dir.deleteRecursively() }
    }

    @Test
    fun downloadToFileReportsUnknownContentLength() {
        val payload = ByteArray(4096) { 7 }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/unknown") { exchange -> exchange.sendResponseHeaders(200, 0); exchange.responseBody.use { it.write(payload) } }
        server.start()
        val dir = Files.createTempDirectory("rxzone-http-unknown-").toFile()
        try {
            val updates = mutableListOf<Pair<Long, Long?>>()
            val success = HttpUtil.downloadToFile(UrlContentRequest(url = "http://127.0.0.1:${server.address.port}/unknown", timeout = 5000, httpPort = 0), File(dir, "unknown.bin")) { read, total -> updates += read to total }
            assertEquals(true, success)
            assertEquals(payload.size.toLong(), updates.last().first)
            assertEquals(null, updates.last().second)
        } finally { server.stop(0); dir.deleteRecursively() }
    }

    @Test
    fun downloadToFileReturnsFalseForHttpFailure() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/failure") { exchange -> exchange.sendResponseHeaders(503, -1); exchange.close() }
        server.start()
        val dir = Files.createTempDirectory("rxzone-http-failure-").toFile()
        try {
            val updates = mutableListOf<Pair<Long, Long?>>()
            val success = HttpUtil.downloadToFile(UrlContentRequest(url = "http://127.0.0.1:${server.address.port}/failure", timeout = 5000, httpPort = 0), File(dir, "failure.bin")) { read, total -> updates += read to total }
            assertEquals(false, success)
            assertEquals(emptyList<Pair<Long, Long?>>(), updates)
        } finally { server.stop(0); dir.deleteRecursively() }
    }

    @Test
    fun downloadToFileExposesTheActiveCallForCancellation() {
        val dir = Files.createTempDirectory("rxzone-http-cancel-").toFile()
        try {
            var callWasCancelled = false
            val target = File(dir, "cancelled.bin")
            val success = HttpUtil.downloadToFile(
                UrlContentRequest(url = "http://127.0.0.1:1/cancel", timeout = 5000, httpPort = 0),
                target,
                onCall = { call ->
                    call.cancel()
                    callWasCancelled = call.isCanceled()
                }
            )

            assertEquals(false, success)
            assertEquals(true, callWasCancelled)
            assertEquals(false, target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

}