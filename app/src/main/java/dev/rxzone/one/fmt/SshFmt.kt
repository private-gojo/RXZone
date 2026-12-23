package dev.rxzone.one.fmt

import dev.rxzone.one.dto.entities.ProfileItem
import dev.rxzone.one.enums.EConfigType
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** SSH URI format: ssh://user:password@host:port?transport=... */
object SshFmt {
    private val transports = setOf("direct", "payload", "proxy", "ssl", "ssl_payload", "ws", "ssl_ws")

    fun parse(raw: String): ProfileItem? = runCatching {
        val uri = URI(raw.trim())
        require(uri.scheme.equals("ssh", ignoreCase = true))
        val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port.takeIf { it in 1..65535 } ?: 22
        val userInfo = uri.rawUserInfo.orEmpty()
        val separator = userInfo.indexOf(':')
        val username = decode(if (separator >= 0) userInfo.substring(0, separator) else userInfo)
        val password = decode(if (separator >= 0) userInfo.substring(separator + 1) else "")
        val query = uri.rawQuery.orEmpty().split('&').mapNotNull { item ->
            if (item.isBlank()) return@mapNotNull null
            val pair = item.split('=', limit = 2)
            decode(pair[0]).lowercase() to decode(pair.getOrElse(1) { "" })
        }.toMap()
        val transport = query["transport"]?.lowercase() ?: "direct"
        require(transport in transports)
        ProfileItem.create(EConfigType.SSH).apply {
            server = host
            serverPort = port.toString()
            this.username = username
            this.password = password
            remarks = decode(uri.rawFragment).ifBlank { "$host:$port" }
            sshTransport = transport
            sshPayload = query["payload"]
            sshProxy = query["proxy"]
            sni = query["sni"]
            this.host = query["host"]
            path = query["path"]
            sshUdpgwPort = query["udpgw"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 7300
            sshPoolSize = query["pool"]?.toIntOrNull()?.takeIf { it in 1..4 } ?: 1
            sshEnhanced = query["enhanced"]?.toBooleanStrictOrNull() ?: false
        }
    }.getOrNull()

    fun toUri(config: ProfileItem): String {
        val host = config.server?.trim().orEmpty()
        if (host.isBlank()) return ""
        val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        val port = config.serverPort?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 22
        val auth = "${encode(config.username.orEmpty())}:${encode(config.password.orEmpty())}@"
        val params = linkedMapOf(
            "transport" to (config.sshTransport ?: "direct"),
            "payload" to config.sshPayload.orEmpty(),
            "proxy" to config.sshProxy.orEmpty(),
            "sni" to config.sni.orEmpty(),
            "host" to config.host.orEmpty(),
            "path" to config.path.orEmpty(),
            "udpgw" to (config.sshUdpgwPort ?: 7300).toString(),
            "pool" to (config.sshPoolSize ?: 1).toString(),
            "enhanced" to (config.sshEnhanced == true).toString(),
        ).filterValues { it.isNotEmpty() }
        val query = params.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
        val fragment = config.remarks.takeIf { it.isNotBlank() }?.let { "#${encode(it)}" }.orEmpty()
        return "$auth$formattedHost:$port?$query$fragment"
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")
}
