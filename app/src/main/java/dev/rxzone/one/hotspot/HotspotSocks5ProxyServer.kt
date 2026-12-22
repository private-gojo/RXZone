package dev.rxzone.one.hotspot

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Semaphore

/**
 * SOCKS5 TCP CONNECT proxy for hotspot clients.
 *
 * The client-facing listener accepts no-auth SOCKS5 and chains every request
 * through the active core's local SOCKS5 endpoint. It never dials destinations
 * directly and returns a failure when no core backend is registered.
 */
class HotspotSocks5ProxyServer(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val handshakeTimeoutMs: Int = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val onError: (Throwable) -> Unit = {},
    maxActiveConnections: Int = MAX_ACTIVE_CONNECTIONS,
    private val clientCredentials: HotspotProxyCredentials? = null,
    private val onFatal: () -> Unit = {},
) : Closeable {

    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val running = AtomicBoolean(false)
    private val connectionSlots = Semaphore(maxActiveConnections.coerceAtLeast(1))
    private val authenticationSlots = Semaphore(MAX_UNAUTHENTICATED_CONNECTIONS)
    private val remoteIpConnections = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    private var listener: ServerSocket? = null

    @Synchronized
    @Throws(IOException::class)
    fun start(bindAddress: InetAddress, port: Int) {
        check(!running.get()) { "SOCKS5 proxy is already running." }
        require(port in 1..65535) { "SOCKS5 proxy port is invalid." }

        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(bindAddress, port))
        listener = server
        running.set(true)
        Thread({ acceptClients(server) }, "rx-hotspot-socks-accept").apply {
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
                    }, "rx-hotspot-socks-client").apply {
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
                socket.soTimeout = handshakeTimeoutMs
                val input = DataInputStream(DeadlineInputStream(socket, socket.getInputStream(), handshakeTimeoutMs))
                val output = socket.getOutputStream()
                if (!negotiateClient(input, output, remoteIp)) return
                if (authenticationPermitHeld) {
                    authenticationSlots.release()
                    authenticationPermitHeld = false
                }

                val request = readRequest(input)
                if (request.command != CMD_CONNECT) {
                    writeReply(output, REPLY_COMMAND_NOT_SUPPORTED)
                    return
                }

                if (!HotspotDestinationPolicy.isAllowed(request.host)) {
                    writeReply(output, 2)
                    return
                }
                val upstream = connectThroughBackend(request.host, request.port)
                if (upstream == null) {
                    writeReply(output, REPLY_GENERAL_FAILURE)
                    return
                }

                upstream.use { remote ->
                    writeReply(output, REPLY_SUCCEEDED)
                    output.flush()
                    relayBidirectional(socket, remote)
                }
            } catch (error: SocksRequestException) {
                runCatching { writeReply(socket.getOutputStream(), error.replyCode) }
            } catch (error: Throwable) {
                if (running.get()) onError(error)
                runCatching { writeReply(socket.getOutputStream(), REPLY_GENERAL_FAILURE) }
            } finally {
                if (authenticationPermitHeld) authenticationSlots.release()
                clients.remove(socket)
            }
        }
    }

    internal fun negotiateClient(input: InputStream, output: OutputStream, remoteIp: String): Boolean {
        if (clientCredentials != null && HotspotAuthThrottle.shared.isBlocked(remoteIp)) {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), METHOD_UNACCEPTABLE.toByte()))
            output.flush()
            return false
        }
        val version = input.read()
        val methodCount = input.read()
        if (version != SOCKS_VERSION || methodCount !in 1..255) {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), METHOD_UNACCEPTABLE.toByte()))
            output.flush()
            return false
        }
        val methods = runCatching { readExact(input, methodCount).map { it.toInt() and 0xff }.toSet() }
            .getOrElse {
                output.write(byteArrayOf(SOCKS_VERSION.toByte(), METHOD_UNACCEPTABLE.toByte()))
                output.flush()
                return false
            }
        val requiredMethod = if (clientCredentials == null) METHOD_NO_AUTH else METHOD_USERNAME_PASSWORD
        if (requiredMethod !in methods) {
            if (clientCredentials != null) HotspotAuthThrottle.shared.recordFailure(remoteIp)
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), METHOD_UNACCEPTABLE.toByte()))
            output.flush()
            return false
        }
        output.write(byteArrayOf(SOCKS_VERSION.toByte(), requiredMethod.toByte()))
        output.flush()
        return if (requiredMethod == METHOD_USERNAME_PASSWORD) {
            authenticateUsernamePassword(input, output, clientCredentials!!, remoteIp)
        } else true
    }

    private fun authenticateUsernamePassword(
        input: InputStream,
        output: OutputStream,
        credentials: HotspotProxyCredentials,
        remoteIp: String,
    ): Boolean {
        val valid = runCatching {
            val version = input.read()
            val usernameLength = input.read()
            if (version != AUTH_VERSION || usernameLength !in 1..255) return@runCatching false
            val username = readExact(input, usernameLength)
            val passwordLength = input.read()
            if (passwordLength !in 1..255) return@runCatching false
            val password = readExact(input, passwordLength)
            credentials.matches(username, password)
        }.getOrDefault(false)
        if (valid) HotspotAuthThrottle.shared.recordSuccess(remoteIp)
        else HotspotAuthThrottle.shared.recordFailure(remoteIp)
        output.write(byteArrayOf(AUTH_VERSION.toByte(), (if (valid) AUTH_SUCCESS else AUTH_FAILURE).toByte()))
        output.flush()
        return valid
    }

    internal fun readRequest(input: InputStream): SocksRequest {
        val version = input.read()
        val command = input.read()
        val reserved = input.read()
        val addressType = input.read()
        if (version != SOCKS_VERSION || command < 0 || reserved != 0 || addressType < 0) {
            throw SocksRequestException(REPLY_GENERAL_FAILURE, "Malformed SOCKS5 request.")
        }

        val host = when (addressType) {
            ATYP_IPV4 -> readExact(input, 4).joinToString(".") { (it.toInt() and 0xff).toString() }
            ATYP_DOMAIN -> {
                val length = input.read()
                if (length !in 1..255) throw SocksRequestException(REPLY_ADDRESS_NOT_SUPPORTED, "Invalid domain length.")
                String(readExact(input, length), StandardCharsets.US_ASCII)
            }
            ATYP_IPV6 -> {
                val bytes = readExact(input, 16)
                InetAddress.getByAddress(bytes).hostAddress
            }
            else -> throw SocksRequestException(REPLY_ADDRESS_NOT_SUPPORTED, "Unsupported SOCKS5 address type.")
        }
        val portBytes = readExact(input, 2)
        val port = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
        if (host.isBlank() || (command == CMD_CONNECT && port !in 1..65535)) {
            throw SocksRequestException(REPLY_GENERAL_FAILURE, "Invalid SOCKS5 destination.")
        }
        return SocksRequest(command, host, port, addressType)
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

    private fun writeReply(output: OutputStream, replyCode: Int) {
        output.write(byteArrayOf(
            SOCKS_VERSION.toByte(), replyCode.toByte(), 0,
            ATYP_IPV4.toByte(), 0, 0, 0, 0, 0, 0
        ))
        output.flush()
    }

    private fun relayBidirectional(client: Socket, upstream: Socket) {
        HotspotRelay.relayBidirectional(client, upstream, IDLE_TIMEOUT_MS, RELAY_POLL_INTERVAL_MS, "rx-hotspot-socks")
    }

    internal data class SocksRequest(
        val command: Int,
        val host: String,
        val port: Int,
        val addressType: Int,
    )

    private class SocksRequestException(
        val replyCode: Int,
        message: String,
    ) : IOException(message)

    private fun readExact(input: InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = input.read(bytes, offset, size - offset)
            if (count < 0) throw SocksRequestException(REPLY_GENERAL_FAILURE, "Incomplete SOCKS5 request.")
            offset += count
        }
        return bytes
    }

    private class DeadlineInputStream(
        private val socket: Socket,
        private val delegate: InputStream,
        timeoutMs: Int,
    ) : InputStream() {
        private val deadlineNanos = System.nanoTime() + timeoutMs.coerceAtLeast(1) * 1_000_000L

        private fun updateTimeout() {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) throw java.net.SocketTimeoutException("SOCKS5 handshake deadline exceeded.")
            socket.soTimeout = ((remainingNanos + 999_999L) / 1_000_000L)
                .coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        override fun read(): Int {
            updateTimeout()
            return delegate.read()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            updateTimeout()
            return delegate.read(buffer, offset, length)
        }

        override fun close() = delegate.close()
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 15_000
        const val MAX_ACTIVE_CONNECTIONS = 128
        const val IDLE_TIMEOUT_MS = 5 * 60 * 1000
        const val MAX_UNAUTHENTICATED_CONNECTIONS = 16
        private const val RELAY_POLL_INTERVAL_MS = 30_000
        private const val MAX_CONNECTIONS_PER_REMOTE_IP = 48

        internal const val SOCKS_VERSION = 5
        internal const val METHOD_NO_AUTH = 0
        internal const val METHOD_USERNAME_PASSWORD = 2
        private const val AUTH_VERSION = 1
        private const val AUTH_SUCCESS = 0
        private const val AUTH_FAILURE = 1
        internal const val METHOD_UNACCEPTABLE = 0xff
        internal const val CMD_CONNECT = 1
        internal const val ATYP_IPV4 = 1
        internal const val ATYP_DOMAIN = 3
        internal const val ATYP_IPV6 = 4
        internal const val REPLY_SUCCEEDED = 0
        internal const val REPLY_GENERAL_FAILURE = 1
        internal const val REPLY_COMMAND_NOT_SUPPORTED = 7
        internal const val REPLY_ADDRESS_NOT_SUPPORTED = 8
    }
}
