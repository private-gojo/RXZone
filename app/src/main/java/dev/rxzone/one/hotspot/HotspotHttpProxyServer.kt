package dev.rxzone.one.hotspot

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Semaphore

/**
 * HTTP forward proxy for hotspot clients.
 *
 * Client traffic is always chained through the currently registered core SOCKS5
 * endpoint. A missing backend fails closed; this server never opens a direct
 * destination connection.
 */
class HotspotHttpProxyServer(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val headerTimeoutMs: Int = DEFAULT_HEADER_TIMEOUT_MS,
    private val onError: (Throwable) -> Unit = {},
    maxActiveConnections: Int = MAX_ACTIVE_CONNECTIONS,
    private val clientCredentials: HotspotProxyCredentials? = null,
    private val base64Decoder: (String) -> ByteArray = {
        android.util.Base64.decode(it, android.util.Base64.DEFAULT)
    },
    private val onFatal: () -> Unit = {},
) : Closeable {

    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val running = AtomicBoolean(false)
    private val connectionSlots = Semaphore(maxActiveConnections.coerceAtLeast(1))
    private val authenticationSlots = Semaphore(MAX_UNAUTHENTICATED_CONNECTIONS)
    private val remoteIpConnections = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    private var listener: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Synchronized
    @Throws(IOException::class)
    fun start(bindAddress: InetAddress, port: Int) {
        check(!running.get()) { "HTTP proxy is already running." }
        require(port in 1..65535) { "HTTP proxy port is invalid." }

        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(bindAddress, port))
        listener = server
        running.set(true)

        acceptThread = Thread({ acceptClients(server) }, "rx-hotspot-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    override fun close() {
        running.set(false)
        runCatching { listener?.close() }
        listener = null
        clients.toList().forEach { runCatching { it.close() } }
        clients.clear()
        acceptThread = null
    }

    private fun tryAcquireRemoteIp(remoteIp: String): Boolean = synchronized(remoteIpConnections) {
        val count = remoteIpConnections[remoteIp] ?: AtomicInteger().also {
            remoteIpConnections[remoteIp] = it
        }
        if (count.get() >= MAX_CONNECTIONS_PER_REMOTE_IP) false
        else {
            count.incrementAndGet()
            true
        }
    }

    private fun releaseRemoteIp(remoteIp: String) {
        synchronized(remoteIpConnections) {
            val count = remoteIpConnections[remoteIp] ?: return
            if (count.decrementAndGet() <= 0) remoteIpConnections.remove(remoteIp, count)
        }
    }

    private fun acceptClients(server: ServerSocket) {
        while (running.get()) {
            try {
                val client = server.accept()
                if (!running.get()) {
                    client.close()
                    break
                }
                if (!connectionSlots.tryAcquire()) {
                    client.close()
                    continue
                }
                val remoteIp = client.inetAddress?.hostAddress.orEmpty()
                if (!tryAcquireRemoteIp(remoteIp)) {
                    connectionSlots.release()
                    client.close()
                    continue
                }
                clients.add(client)
                try {
                    Thread({
                        try {
                            handleClient(client)
                        } finally {
                            releaseRemoteIp(remoteIp)
                            connectionSlots.release()
                        }
                    }, "rx-hotspot-http-client").apply {
                        isDaemon = true
                        start()
                    }
                } catch (error: Throwable) {
                    clients.remove(client)
                    releaseRemoteIp(remoteIp)
                    connectionSlots.release()
                    runCatching { client.close() }
                    onError(error)
                }
            } catch (error: IOException) {
                if (running.get()) {
                    running.set(false)
                    onError(error)
                    runCatching { server.close() }
                    onFatal()
                }
                break
            } catch (error: Throwable) {
                onError(error)
                if (running.get()) {
                    try {
                        Thread.sleep(100)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            var authenticationPermitHeld = false
            try {
                val remoteIp = socket.inetAddress?.hostAddress ?: return
                if (clientCredentials != null) {
                    if (!authenticationSlots.tryAcquire()) return
                    authenticationPermitHeld = true
                }
                socket.soTimeout = headerTimeoutMs
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val rawHead = readHeaderBlock(input, socket) ?: return
                val request = parseRequestHead(rawHead)
                if (!authenticateClient(request.headers, remoteIp)) {
                    writeAuthenticationRequired(output)
                    return
                }
                if (authenticationPermitHeld) {
                    authenticationSlots.release()
                    authenticationPermitHeld = false
                }
                if (!HotspotDestinationPolicy.isAllowed(request.host)) {
                    writeError(output, 403, "Forbidden", "Destination not allowed.")
                    return
                }
                val upstream = connectThroughBackend(request.host, request.port)
                if (upstream == null) {
                    writeError(output, 503, "Service Unavailable", "Tunnel core SOCKS5 upstream is unavailable.")
                    return
                }

                upstream.use { remote ->
                    if (request.isConnect) {
                        output.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: RXZone\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                        output.flush()
                    } else {
                        val connectionTokens = request.headers
                            .filter { it.first.equals("connection", true) }
                            .flatMap { it.second.split(',') }
                            .map { it.trim() }
                        val upgradeValue = request.headers
                            .firstOrNull { it.first.equals("upgrade", true) }
                            ?.second
                        val isWebSocketUpgrade = upgradeValue
                            ?.split(',')
                            ?.any { it.trim().equals("websocket", true) } == true &&
                            connectionTokens.any { it.equals("upgrade", true) }
                        val forwarded = buildString {
                            append(request.method).append(' ').append(request.path).append(' ')
                                .append(request.version).append("\r\n")
                            request.headers.forEach { (name, value) ->
                                if (!name.equals("proxy-connection", true) &&
                                    !name.equals("proxy-authorization", true) &&
                                    !name.equals("connection", true)
                                ) {
                                    append(name).append(": ").append(value).append("\r\n")
                                }
                            }
                            if (request.headers.none { it.first.equals("host", true) }) {
                                append("Host: ").append(request.hostHeader).append("\r\n")
                            }
                            append(if (isWebSocketUpgrade) "Connection: Upgrade\r\n" else "Connection: close\r\n")
                            append("\r\n")
                        }
                        remote.getOutputStream().write(forwarded.toByteArray(StandardCharsets.ISO_8859_1))
                        remote.getOutputStream().flush()
                    }
                    relayBidirectional(socket, remote)
                }
            } catch (error: HttpRequestException) {
                runCatching { writeError(socket.getOutputStream(), 400, "Bad Request", error.message ?: "Invalid request.") }
            } catch (error: Throwable) {
                if (running.get()) onError(error)
                runCatching { writeError(socket.getOutputStream(), 502, "Bad Gateway", "Unable to reach the requested destination through the tunnel.") }
            } finally {
                if (authenticationPermitHeld) authenticationSlots.release()
                clients.remove(socket)
            }
        }
    }

    internal fun authenticateClient(headers: List<Pair<String, String>>, remoteIp: String): Boolean {
        val credentials = clientCredentials ?: return true
        val blocked = HotspotAuthThrottle.shared.isBlocked(remoteIp)
        val values = headers.filter { it.first.equals("proxy-authorization", true) }
        if (values.isEmpty()) return false
        val value = values.singleOrNull()?.second?.trim()
        val separator = value?.indexOf(' ') ?: -1
        val decoded = if (separator > 0 && value!!.substring(0, separator).equals("Basic", true)) {
            runCatching { base64Decoder(value.substring(separator + 1).trim()) }.getOrNull()
        } else null
        val colon = decoded?.indexOf(':'.code.toByte()) ?: -1
        val valid = decoded != null && colon > 0 && colon < decoded.lastIndex &&
            credentials.matches(
                decoded.copyOfRange(0, colon),
                decoded.copyOfRange(colon + 1, decoded.size),
            )
        if (valid) HotspotAuthThrottle.shared.recordSuccess(remoteIp)
        else if (!blocked) HotspotAuthThrottle.shared.recordFailure(remoteIp)
        return valid
    }

    private fun writeAuthenticationRequired(output: OutputStream) {
        val response = (
            "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                "Proxy-Authenticate: Basic realm=\"RXZone\", charset=\"UTF-8\"\r\n" +
                "Connection: close\r\nContent-Length: 0\r\n\r\n"
            ).toByteArray(StandardCharsets.ISO_8859_1)
        output.write(response)
        output.flush()
    }

    private fun connectThroughBackend(host: String, port: Int): Socket? {
        val upstream = HotspotBackendRegistry.getUpstream() ?: return null
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(upstream.host, upstream.port), connectTimeoutMs)
            socket.soTimeout = connectTimeoutMs
            Socks5Handshake.connect(socket, host, port, upstream.username, upstream.password)
            socket.soTimeout = 0
            socket
        } catch (error: Throwable) {
            runCatching { socket.close() }
            throw error
        }
    }

    private fun relayBidirectional(client: Socket, upstream: Socket) {
        HotspotRelay.relayBidirectional(client, upstream, IDLE_TIMEOUT_MS, RELAY_POLL_INTERVAL_MS, "rx-hotspot-http")
    }

    internal data class ParsedRequest(
        val method: String,
        val version: String,
        val host: String,
        val port: Int,
        val path: String,
        val hostHeader: String,
        val headers: List<Pair<String, String>>,
        val isConnect: Boolean,
    )

    internal fun parseRequestHead(rawHead: ByteArray): ParsedRequest {
        val text = String(rawHead, StandardCharsets.ISO_8859_1)
        val lines = text.split("\r\n")
        val requestLine = lines.firstOrNull()?.trim().orEmpty().split(Regex("\\s+"), limit = 3)
        if (requestLine.size != 3) throw HttpRequestException("Malformed HTTP request line.")
        val method = requestLine[0].uppercase()
        val target = requestLine[1]
        val version = requestLine[2]
        if (!version.matches(Regex("HTTP/1\\.[01]"))) throw HttpRequestException("Unsupported HTTP version.")

        val headers = mutableListOf<Pair<String, String>>()
        lines.drop(1).filter { it.isNotEmpty() }.forEach { line ->
            val separator = line.indexOf(':')
            if (separator <= 0) throw HttpRequestException("Malformed HTTP header.")
            val name = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            if (name.isEmpty() || name.any { it <= ' ' || it >= '\u007f' }) {
                throw HttpRequestException("Invalid HTTP header name.")
            }
            headers += name to value
        }

        if (method == "CONNECT") {
            val authority = parseAuthority(target, 443)
            return ParsedRequest(method, version, authority.first, authority.second, "", target, headers, true)
        }

        val uri = runCatching { URI(target) }.getOrElse { throw HttpRequestException("Invalid absolute HTTP URL.") }
        if (!uri.scheme.equals("http", true) || uri.host.isNullOrBlank()) {
            throw HttpRequestException("Only absolute-form plain HTTP requests are supported.")
        }
        val host = uri.host
        val port = if (uri.port == -1) 80 else uri.port
        if (port !in 1..65535) throw HttpRequestException("Invalid destination port.")
        val path = buildString {
            append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            uri.rawQuery?.let { append('?').append(it) }
        }
        val hostHeader = headers.firstOrNull { it.first.equals("host", true) }?.second
            ?: if (uri.port == -1 || uri.port == 80) host else "$host:$port"
        return ParsedRequest(method, version, host, port, path, hostHeader, headers, false)
    }

    private fun readHeaderBlock(input: InputStream, socket: Socket): ByteArray? {
        val buffer = ByteArrayOutputStream()
        var matched = 0
        val deadlineNanos = System.nanoTime() + headerTimeoutMs.coerceAtLeast(1) * 1_000_000L
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (buffer.size() < MAX_HEADER_BYTES) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) throw java.net.SocketTimeoutException("HTTP header deadline exceeded.")
            socket.soTimeout = ((remainingNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val value = input.read()
            if (value < 0) return if (buffer.size() == 0) null else throw HttpRequestException("Incomplete HTTP headers.")
            buffer.write(value)
            if (value.toByte() == terminator[matched]) {
                matched++
                if (matched == terminator.size) return buffer.toByteArray()
            } else {
                matched = if (value == 13) 1 else 0
            }
        }
        throw HttpRequestException("HTTP headers exceed the size limit.")
    }

    private fun writeError(output: OutputStream, status: Int, reason: String, message: String) {
        val body = message.toByteArray(StandardCharsets.UTF_8)
        output.write("HTTP/1.1 $status $reason\r\nConnection: close\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int> {
        val value = authority.trim()
        if (value.isEmpty() || value.contains('@')) throw HttpRequestException("Invalid destination authority.")
        val host: String
        val port: Int
        if (value.startsWith("[")) {
            val end = value.indexOf(']')
            if (end <= 1) throw HttpRequestException("Invalid IPv6 destination.")
            host = value.substring(1, end)
            port = if (end + 1 < value.length) {
                if (value[end + 1] != ':') throw HttpRequestException("Invalid destination port.")
                value.substring(end + 2).toIntOrNull() ?: throw HttpRequestException("Invalid destination port.")
            } else defaultPort
        } else {
            val separator = value.lastIndexOf(':')
            if (separator >= 0) {
                if (value.indexOf(':') != separator) throw HttpRequestException("IPv6 destinations must use brackets.")
                host = value.substring(0, separator)
                port = value.substring(separator + 1).toIntOrNull() ?: throw HttpRequestException("Invalid destination port.")
            } else {
                host = value
                port = defaultPort
            }
        }
        if (host.isBlank() || port !in 1..65535) throw HttpRequestException("Invalid destination authority.")
        return host to port
    }

    private class HttpRequestException(message: String) : IOException(message)

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_HEADER_TIMEOUT_MS = 15_000
        const val MAX_HEADER_BYTES = 32 * 1024
        const val MAX_ACTIVE_CONNECTIONS = 128
        const val IDLE_TIMEOUT_MS = 5 * 60 * 1000
        const val MAX_UNAUTHENTICATED_CONNECTIONS = 16
        private const val RELAY_POLL_INTERVAL_MS = 30_000
        private const val MAX_CONNECTIONS_PER_REMOTE_IP = 48
    }
}

internal object Socks5Handshake {
    fun connect(socket: Socket, destinationHost: String, destinationPort: Int, username: String?, password: String?) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val authenticate = username != null && password != null
        output.write(if (authenticate) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
        output.flush()

        val version = input.read()
        val method = input.read()
        if (version != 5 || method == 0xff || method < 0) throw IOException("SOCKS5 upstream rejected authentication methods.")
        if (method == 2) {
            if (!authenticate) throw IOException("SOCKS5 upstream requires credentials.")
            val userBytes = username!!.toByteArray(StandardCharsets.UTF_8)
            val passBytes = password!!.toByteArray(StandardCharsets.UTF_8)
            if (userBytes.size !in 1..255 || passBytes.size !in 1..255) throw IOException("SOCKS5 credentials have invalid length.")
            output.write(byteArrayOf(1, userBytes.size.toByte()))
            output.write(userBytes)
            output.write(passBytes.size)
            output.write(passBytes)
            output.flush()
            if (input.read() != 1 || input.read() != 0) throw IOException("SOCKS5 upstream authentication failed.")
        } else if (method != 0) {
            throw IOException("SOCKS5 upstream selected an unsupported authentication method.")
        }

        val ipv4 = parseIpv4(destinationHost)
        val ipv6 = if (destinationHost.contains(':')) {
            runCatching { java.net.InetAddress.getByName(destinationHost).address.takeIf { it.size == 16 } }.getOrNull()
        } else null
        when {
            ipv4 != null -> {
                output.write(byteArrayOf(5, 1, 0, 1))
                output.write(ipv4)
            }
            ipv6 != null -> {
                output.write(byteArrayOf(5, 1, 0, 4))
                output.write(ipv6)
            }
            else -> {
                val hostBytes = java.net.IDN.toASCII(destinationHost).toByteArray(StandardCharsets.US_ASCII)
                if (hostBytes.isEmpty() || hostBytes.size > 255) throw IOException("Destination host is invalid.")
                output.write(byteArrayOf(5, 1, 0, 3, hostBytes.size.toByte()))
                output.write(hostBytes)
            }
        }
        output.write(byteArrayOf((destinationPort ushr 8).toByte(), destinationPort.toByte()))
        output.flush()

        val reply = readExactly(input, 4)
        if (reply[0].toInt() != 5 || reply[1].toInt() != 0) {
            throw IOException("SOCKS5 upstream connection failed with code ${reply[1].toInt() and 0xff}.")
        }
        when (reply[3].toInt() and 0xff) {
            1 -> readExactly(input, 4 + 2)
            3 -> readExactly(input, (input.read().also { if (it < 0) throw IOException("Incomplete SOCKS5 reply.") }) + 2)
            4 -> readExactly(input, 16 + 2)
            else -> throw IOException("SOCKS5 upstream returned an invalid address type.")
        }
    }

    private fun parseIpv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull()?.takeIf { value -> value in 0..255 } ?: return null }
        return octets.map { it.toByte() }.toByteArray()
    }

    private fun readExactly(input: InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = input.read(bytes, offset, size - offset)
            if (count < 0) throw IOException("Incomplete SOCKS5 response.")
            offset += count
        }
        return bytes
    }
}
