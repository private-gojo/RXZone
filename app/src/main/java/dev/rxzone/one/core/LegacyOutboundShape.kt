package dev.rxzone.one.core

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Converts removed legacy outbound settings shapes for the current Xray parser.
 *
 * Conversion is runtime-only: callers pass raw JSON and stored profile data is never changed.
 * Ambiguous multi-server or multi-user configurations are deliberately left untouched.
 */
internal object LegacyOutboundShape {
    private val userProtocols = setOf("vless", "socks", "http")
    private val serverProtocols = setOf("trojan", "shadowsocks", "socks", "http")

    fun convertConfig(raw: String): String {
        val root = runCatching { JsonParser.parseString(raw) }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: return raw
        val outbounds = root.get("outbounds")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?: return raw

        var changed = false
        outbounds.forEach { element ->
            if (element.isJsonObject && convertOutbound(element.asJsonObject)) {
                changed = true
            }
        }
        return if (changed) root.toString() else raw
    }

    fun convertOutbound(raw: String): String {
        val outbound = runCatching { JsonParser.parseString(raw) }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: return raw
        return if (convertOutbound(outbound)) outbound.toString() else raw
    }

    internal fun convertOutbound(outbound: JsonObject): Boolean {
        val protocol = outbound.get("protocol")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
            ?.lowercase()
            ?: return false
        val settings = outbound.get("settings")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: return false

        return when {
            protocol == "vless" -> convertVless(settings)
            protocol in serverProtocols -> convertServers(settings, protocol in userProtocols)
            else -> false
        }
    }

    private fun convertVless(settings: JsonObject): Boolean {
        val entries = settings.get("vnext")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?: return false
        if (entries.size() != 1 || !entries[0].isJsonObject) return false

        val server = entries[0].asJsonObject
        val userResult = readOptionalSingleUser(server)
        if (!userResult.valid) return false

        copyFields(server, settings, excluded = setOf("users"))
        userResult.user?.let { copyFields(it, settings) }
        val encryption = settings.get("encryption")
        if (encryption == null || encryption.isJsonNull ||
            (encryption.isJsonPrimitive && encryption.asJsonPrimitive.isString && encryption.asString.isBlank())
        ) {
            settings.addProperty("encryption", "none")
        }
        settings.remove("vnext")
        return true
    }

    private fun convertServers(settings: JsonObject, supportsUsers: Boolean): Boolean {
        val entries = settings.get("servers")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?: return false
        if (entries.size() != 1 || !entries[0].isJsonObject) return false

        val server = entries[0].asJsonObject
        val userResult = if (server.has("users")) {
            if (!supportsUsers) return false
            readOptionalSingleUser(server)
        } else {
            UserResult(valid = true, user = null)
        }
        if (!userResult.valid) return false

        copyFields(server, settings, excluded = setOf("users"))
        userResult.user?.let { copyFields(it, settings) }
        settings.remove("servers")
        return true
    }

    private data class UserResult(val valid: Boolean, val user: JsonObject?)

    private fun readOptionalSingleUser(server: JsonObject): UserResult {
        val element = server.get("users") ?: return UserResult(valid = true, user = null)
        if (element.isJsonNull) return UserResult(valid = true, user = null)
        if (!element.isJsonArray) return UserResult(valid = false, user = null)
        val users: JsonArray = element.asJsonArray
        if (users.size() > 1 || (users.size() == 1 && !users[0].isJsonObject)) {
            return UserResult(valid = false, user = null)
        }
        return UserResult(valid = true, user = users.firstOrNull()?.asJsonObject)
    }

    private fun copyFields(
        source: JsonObject,
        target: JsonObject,
        excluded: Set<String> = emptySet()
    ) {
        source.entrySet().forEach { (name, value) ->
            if (name !in excluded && !target.has(name)) {
                target.add(name, value.deepCopy())
            }
        }
    }
}
