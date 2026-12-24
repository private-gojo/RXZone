package dev.rxzone.one.core

import dev.rxzone.one.dto.V2rayConfig
import dev.rxzone.one.dto.entities.ProfileItem
import dev.rxzone.one.enums.EConfigType
import java.net.Inet6Address
import java.net.InetAddress

/** Runtime-only compatibility bridge for public VLESS/Trojan WS-family outbounds. */
internal object PlaintextBridge {
    const val PLACEHOLDER_ADDRESS = "127.255.0.1"
    const val TAG_PREFIX = "rxz-bare-"

    private val supportedNetworks = setOf("ws", "httpupgrade", "xhttp")

    fun markEligible(
        profile: ProfileItem,
        outbound: V2rayConfig.OutboundBean,
        allowForSession: Boolean,
    ): Boolean {
        val stream = outbound.streamSettings
        val settings = outbound.settings
        val eligible = allowForSession &&
            profile.browserDialerMode.isNullOrBlank() &&
            profile.configType != EConfigType.CUSTOM &&
            profile.configType != EConfigType.CUSTOM_OUTBOUND &&
            (profile.configType == EConfigType.VLESS || profile.configType == EConfigType.TROJAN) &&
            outbound.protocol.lowercase() in setOf("vless", "trojan") &&
            settings != null &&
            settings.address is String &&
            (settings.port ?: 0) in 1..65535 &&
            stream != null &&
            stream.security.isPlaintextSecurity() &&
            stream.network?.lowercase()?.let { it in supportedNetworks } == true &&
            (outbound.protocol.lowercase() != "vless" ||
                settings.encryption.isNullOrBlank() ||
                settings.encryption.equals("none", ignoreCase = true)) &&
            !isPrivateAddressLiteral(settings.address as? String)

        outbound.plaintextBridgeEligible = eligible
        return eligible
    }

    fun apply(config: V2rayConfig) {
        val selectors = config.routing.balancers.orEmpty().flatMap { it.selector }
        apply(config.outbounds, selectors)
    }

    internal fun apply(
        outbounds: MutableList<V2rayConfig.OutboundBean>,
        selectorPrefixes: List<String> = emptyList(),
    ) {
        val usedTags = outbounds.mapTo(mutableSetOf()) { it.tag }
        val bridges = mutableListOf<V2rayConfig.OutboundBean>()

        outbounds.toList().forEach { outbound ->
            if (!outbound.plaintextBridgeEligible) return@forEach
            val settings = outbound.settings ?: return@forEach
            val stream = outbound.streamSettings ?: return@forEach
            val address = settings.address as? String ?: return@forEach
            val port = settings.port ?: return@forEach
            val bridgeTag = createBridgeTag(outbound.tag, usedTags, selectorPrefixes) ?: return@forEach

            ensureTransportHost(stream, address)
            val originalSockopt = stream.sockopt
            settings.address = PLACEHOLDER_ADDRESS
            stream.sockopt = V2rayConfig.OutboundBean.StreamSettingsBean.SockoptBean(
                dialerProxy = bridgeTag
            )

            bridges.add(
                V2rayConfig.OutboundBean(
                    tag = bridgeTag,
                    protocol = "freedom",
                    settings = V2rayConfig.OutboundBean.OutSettingsBean(
                        redirect = formatRedirectAddress(address, port)
                    ),
                    streamSettings = V2rayConfig.OutboundBean.StreamSettingsBean(
                        network = null,
                        sockopt = originalSockopt
                    ),
                    mux = null
                )
            )
            usedTags.add(bridgeTag)
        }
        outbounds.addAll(bridges)
    }

    internal fun isBridgeTag(tag: String): Boolean = tag.startsWith(TAG_PREFIX)

    internal fun isProxyTrafficTag(tag: String): Boolean =
        tag != "direct" && tag != "blocked" && !isBridgeTag(tag)

    private fun createBridgeTag(
        originalTag: String,
        usedTags: Set<String>,
        selectorPrefixes: List<String>,
    ): String? {
        val baseTag = TAG_PREFIX + originalTag
        if (selectorPrefixes.any { it.isEmpty() || baseTag.startsWith(it) }) return null
        var suffix = 0
        while (true) {
            val candidate = TAG_PREFIX + originalTag + if (suffix == 0) "" else "-$suffix"
            if (candidate !in usedTags && selectorPrefixes.none { prefix -> candidate.startsWith(prefix) }) return candidate
            suffix++
        }
    }

    private fun ensureTransportHost(
        stream: V2rayConfig.OutboundBean.StreamSettingsBean,
        originalAddress: String,
    ) {
        val host = if (isIpv6Literal(originalAddress)) bracketIpv6(originalAddress) else originalAddress
        when (stream.network?.lowercase()) {
            "ws" -> {
                val settings = stream.wsSettings
                    ?: V2rayConfig.OutboundBean.StreamSettingsBean.WsSettingsBean().also { stream.wsSettings = it }
                if (settings.host.isNullOrBlank()) settings.host = host
            }
            "httpupgrade" -> {
                val settings = stream.httpupgradeSettings
                    ?: V2rayConfig.OutboundBean.StreamSettingsBean.HttpupgradeSettingsBean().also { stream.httpupgradeSettings = it }
                if (settings.host.isNullOrBlank()) settings.host = host
            }
            "xhttp" -> {
                val settings = stream.xhttpSettings
                    ?: V2rayConfig.OutboundBean.StreamSettingsBean.XhttpSettingsBean().also { stream.xhttpSettings = it }
                if (settings.host.isNullOrBlank()) settings.host = host
            }
        }
    }

    private fun formatRedirectAddress(address: String, port: Int): String {
        val host = if (isIpv6Literal(address)) bracketIpv6(address) else address
        return host + ":" + port
    }

    private fun bracketIpv6(address: String): String =
        "[" + address.removeSurrounding("[", "]") + "]"

    internal fun isPrivateAddressLiteral(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        val unwrapped = address.removeSurrounding("[", "]")
        val ipv4 = parseIpv4(unwrapped)
        if (ipv4 != null) {
            val first = ipv4[0].toInt() and 0xff
            val second = ipv4[1].toInt() and 0xff
            return first == 10 ||
                (first == 172 && second in 16..31) ||
                (first == 192 && second == 168) ||
                first == 127 ||
                (first == 169 && second == 254)
        }
        if (!unwrapped.contains(":")) return false
        val literal = unwrapped.substringBefore('%')
        if (!literal.matches(Regex("[0-9a-fA-F:.]+"))) return false
        val parsed = runCatching { InetAddress.getByName(literal) }.getOrNull() ?: return false
        val bytes = parsed.address
        if (parsed.isLoopbackAddress ||
            parsed.isLinkLocalAddress || parsed.isSiteLocalAddress
        ) return true
        return parsed is Inet6Address && (bytes[0].toInt() and 0xfe) == 0xfc
    }

    private fun isIpv6Literal(address: String): Boolean {
        val literal = address.removeSurrounding("[", "]").substringBefore('%')
        if (!literal.contains(":") || !literal.matches(Regex("[0-9a-fA-F:.]+"))) return false
        return runCatching { InetAddress.getByName(literal) }.isSuccess
    }

    private fun parseIpv4(address: String): ByteArray? {
        val parts = address.split(".")
        if (parts.size != 4) return null
        val values = parts.map { part ->
            if (part.isEmpty() || part.any { !it.isDigit() }) return null
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        }
        return ByteArray(4) { values[it].toByte() }
    }

    private fun String?.isPlaintextSecurity(): Boolean =
        this.isNullOrBlank() || this.equals("none", ignoreCase = true)
}
