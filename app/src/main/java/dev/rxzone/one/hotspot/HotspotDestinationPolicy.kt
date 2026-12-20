package dev.rxzone.one.hotspot

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale

/**
 * Blocks hotspot clients from targeting loopback, local-interface and special-use addresses.
 *
 * Domain names are not resolved here. A domain that resolves to a private or otherwise blocked
 * address is therefore outside this policy's protection.
 */
object HotspotDestinationPolicy {
    private const val OWN_ADDRESS_CACHE_TTL_MS = 5_000L

    @Volatile
    private var cachedOwnAddressKeys: Set<String> = emptySet()

    @Volatile
    private var ownAddressCacheUpdatedAt = 0L

    fun isAllowed(host: String): Boolean {
        val normalized = host.trim()
            .removePrefix("[")
            .removeSuffix("]")
            .trimEnd('.')
            .lowercase(Locale.ROOT)
        if (normalized.isBlank()) return false
        if (normalized == "localhost" || normalized.endsWith(".localhost")) return false

        if (normalized.all(Char::isDigit)) return false
        if (normalized.startsWith("0x") &&
            normalized.drop(2).isNotEmpty() &&
            normalized.drop(2).all { it in '0'..'9' || it in 'a'..'f' }
        ) return false

        if (normalized.all { it.isDigit() || it == '.' }) {
            val parts = normalized.split('.')
            if (parts.size != 4 || parts.any { it.length > 1 && it.startsWith('0') }) return false
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val address = InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() })
            return isAllowedAddress(address)
        }

        if (normalized.contains(':')) {
            val address = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return false
            return isAllowedAddress(address)
        }

        return true
    }

    private fun isAllowedAddress(address: InetAddress): Boolean {
        val effectiveAddress = normalizeMappedIpv4(address)
        if (
            effectiveAddress.isAnyLocalAddress ||
            effectiveAddress.isLoopbackAddress ||
            effectiveAddress.isLinkLocalAddress ||
            effectiveAddress.isMulticastAddress
        ) return false

        if (effectiveAddress is Inet4Address &&
            effectiveAddress.address.all { (it.toInt() and 0xff) == 255 }
        ) return false

        return addressKey(effectiveAddress) !in ownAddressKeys()
    }

    private fun normalizeMappedIpv4(address: InetAddress): InetAddress {
        if (address !is Inet6Address) return address
        val bytes = address.address
        if (
            bytes.size == 16 &&
            bytes.take(10).all { it.toInt() == 0 } &&
            bytes[10] == 0xff.toByte() &&
            bytes[11] == 0xff.toByte()
        ) {
            return runCatching {
                InetAddress.getByAddress(bytes.copyOfRange(12, 16))
            }.getOrDefault(address)
        }
        return address
    }

    private fun ownAddressKeys(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - ownAddressCacheUpdatedAt < OWN_ADDRESS_CACHE_TTL_MS) {
            return cachedOwnAddressKeys
        }
        synchronized(this) {
            val refreshedAt = System.currentTimeMillis()
            if (refreshedAt - ownAddressCacheUpdatedAt < OWN_ADDRESS_CACHE_TTL_MS) {
                return cachedOwnAddressKeys
            }
            val addresses = HashSet<String>()
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val networkInterface = interfaces.nextElement()
                    val interfaceAddresses = networkInterface.inetAddresses
                    while (interfaceAddresses.hasMoreElements()) {
                        val address = interfaceAddresses.nextElement()
                        addresses.add(addressKey(address))
                        addresses.add(addressKey(normalizeMappedIpv4(address)))
                    }
                }
            }
            cachedOwnAddressKeys = addresses
            ownAddressCacheUpdatedAt = refreshedAt
            return addresses
        }
    }

    private fun addressKey(address: InetAddress): String =
        address.address.joinToString(".") { (it.toInt() and 0xff).toString() }
}
