package dev.rxzone.one.core

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class LegacyOutboundShapeTest {
    @Test
    fun convertsLegacyVlessSettings() {
        val converted = convert(
            """{"protocol":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"00000000-0000-4000-8000-000000000001","encryption":"none","flow":"xtls-rprx-vision","level":2,"email":"vless@test"}]}]},"tag":"proxy","streamSettings":{"network":"tcp","security":"none"}}"""
        )
        assertFlat(converted, "vless", mapOf(
            "address" to "127.0.0.1",
            "port" to 443,
            "id" to "00000000-0000-4000-8000-000000000001",
            "encryption" to "none",
            "flow" to "xtls-rprx-vision",
            "level" to 2,
            "email" to "vless@test"
        ))
    }

    @Test
    fun defaultsMissingOrBlankLegacyVlessEncryptionToNone() {
        listOf(
            """{"protocol":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"user-id"}]}]}}""",
            """{"protocol":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"user-id","encryption":""}]}]}}"""
        ).forEach { raw ->
            val converted = convert(raw)
            assertEquals("none", converted.getAsJsonObject("settings").get("encryption").asString)
        }
    }

    @Test
    fun preservesExplicitLegacyVlessEncryption() {
        val converted = convert(
            """{"protocol":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"user-id","encryption":"custom-value"}]}]}}"""
        )
        assertEquals("custom-value", converted.getAsJsonObject("settings").get("encryption").asString)
    }

    @Test
    fun convertsLegacyEntriesWithZeroUsers() {
        val vless = convert(
            """{"protocol":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[]}]}}"""
        )
        assertEquals("127.0.0.1", vless.getAsJsonObject("settings").get("address").asString)
        assertFalse(vless.getAsJsonObject("settings").has("vnext"))

        val socks = convert(
            """{"protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":1080,"users":[]}]}}"""
        )
        assertEquals("127.0.0.1", socks.getAsJsonObject("settings").get("address").asString)
        assertFalse(socks.getAsJsonObject("settings").has("servers"))
    }

    @Test
    fun convertsLegacyTrojanSettings() {
        val converted = convert(
            """{"protocol":"trojan","settings":{"servers":[{"address":"127.0.0.1","port":443,"password":"trojan-secret","level":1,"email":"trojan@test"}]},"tag":"proxy"}"""
        )
        assertFlat(converted, "trojan", mapOf(
            "address" to "127.0.0.1", "port" to 443,
            "password" to "trojan-secret", "level" to 1, "email" to "trojan@test"
        ))
    }

    @Test
    fun convertsLegacyShadowsocksSettings() {
        val converted = convert(
            """{"protocol":"shadowsocks","settings":{"servers":[{"address":"127.0.0.1","port":443,"method":"chacha20-ietf-poly1305","password":"ss-secret","level":1,"email":"ss@test"}]},"tag":"proxy"}"""
        )
        assertFlat(converted, "shadowsocks", mapOf(
            "address" to "127.0.0.1", "port" to 443,
            "method" to "chacha20-ietf-poly1305", "password" to "ss-secret",
            "level" to 1, "email" to "ss@test"
        ))
    }

    @Test
    fun convertsLegacySocksAndHttpSettingsWithOneUser() {
        listOf("socks", "http").forEach { protocol ->
            val converted = convert(
                """{"protocol":"$protocol","settings":{"servers":[{"address":"127.0.0.1","port":1080,"users":[{"user":"legacy-user","pass":"legacy-pass","level":3,"email":"$protocol@test"}]}]},"tag":"proxy"}"""
            )
            assertFlat(converted, protocol, mapOf(
                "address" to "127.0.0.1", "port" to 1080,
                "user" to "legacy-user", "pass" to "legacy-pass",
                "level" to 3, "email" to "$protocol@test"
            ))
        }
    }

    @Test
    fun convertsCustomOutboundBeforeDeserializingIntoTheOutboundDto() {
        val legacy = """{"protocol":"socks","tag":"custom","settings":{"servers":[{"address":"127.0.0.1","port":1080,"users":[{"user":"u","pass":"p"}]}]}}"""
        val runtime = LegacyOutboundShape.convertOutbound(legacy)
        val outbound = com.google.gson.Gson().fromJson(
            runtime,
            dev.rxzone.one.dto.V2rayConfig.OutboundBean::class.java
        )
        assertEquals("127.0.0.1", outbound.settings?.address)
        assertEquals(1080, outbound.settings?.port)
        assertEquals("u", outbound.settings?.user)
        assertEquals("p", outbound.settings?.pass)
    }

    @Test
    fun convertsWholeCustomConfigAndPreservesUnrelatedFields() {
        val raw = """{"log":{"loglevel":"warning"},"outbounds":[{"protocol":"vless","tag":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"00000000-0000-4000-8000-000000000001","encryption":"none"}]}]}},{"protocol":"freedom","tag":"direct","settings":{}}],"routing":{"domainStrategy":"AsIs","rules":[]}}"""
        val converted = JsonParser.parseString(LegacyOutboundShape.convertConfig(raw)).asJsonObject
        val outbounds = converted.getAsJsonArray("outbounds")
        val settings = outbounds[0].asJsonObject.getAsJsonObject("settings")
        assertEquals("127.0.0.1", settings.get("address").asString)
        assertFalse(settings.has("vnext"))
        assertEquals("freedom", outbounds[1].asJsonObject.get("protocol").asString)
        assertTrue(converted.has("routing"))
        assertTrue(converted.has("log"))
    }

    @Test
    fun leavesAmbiguousAndUnsupportedShapesUnchanged() {
        val unchanged = listOf(
            """{"protocol":"vless","settings":{"vnext":[{"address":"a","port":1,"users":[{"id":"one"}]},{"address":"b","port":2,"users":[{"id":"two"}]}]}}""",
            """{"protocol":"vless","settings":{"vnext":[{"address":"a","port":1,"users":[{"id":"one"},{"id":"two"}]}]}}""",
            """{"protocol":"trojan","settings":{"servers":[{"address":"a","port":1},{"address":"b","port":2}]}}""",
            """{"protocol":"socks","settings":{"servers":[{"address":"a","port":1,"users":[{"user":"one"},{"user":"two"}]}]}}""",
            """{"protocol":"vmess","settings":{"vnext":[{"address":"a","port":1,"users":[{"id":"one"}]}]}}""",
            """{"protocol":"trojan","settings":{"servers":[{"address":"a","port":1,"users":[{"user":"one"}]}]}}"""
        )
        unchanged.forEach { raw -> assertEquals(raw, LegacyOutboundShape.convertOutbound(raw)) }
    }

    @Test
    fun writesConvertedProtocolSamplesForXrayConfigValidation() {
        val samples = linkedMapOf(
            "vless" to """{"protocol":"vless","tag":"proxy","settings":{"vnext":[{"address":"127.0.0.1","port":443,"users":[{"id":"00000000-0000-4000-8000-000000000001","encryption":"none"}]}]}}""",
            "trojan" to """{"protocol":"trojan","tag":"proxy","settings":{"servers":[{"address":"127.0.0.1","port":443,"password":"trojan-secret"}]}}""",
            "shadowsocks" to """{"protocol":"shadowsocks","tag":"proxy","settings":{"servers":[{"address":"127.0.0.1","port":443,"method":"chacha20-ietf-poly1305","password":"ss-secret"}]}}""",
            "socks" to """{"protocol":"socks","tag":"proxy","settings":{"servers":[{"address":"127.0.0.1","port":1080,"users":[{"user":"legacy-user","pass":"legacy-pass"}]}]}}""",
            "http" to """{"protocol":"http","tag":"proxy","settings":{"servers":[{"address":"127.0.0.1","port":1080,"users":[{"user":"legacy-user","pass":"legacy-pass"}]}]}}"""
        )
        val output = Path.of(System.getenv("RXZ_RUNTIME_TEST_DIR") ?: "build/plaintext-bridge-runtime")
            .resolve("legacy-outbound")
        Files.createDirectories(output)

        samples.forEach { (protocol, raw) ->
            val converted = JsonParser.parseString(LegacyOutboundShape.convertOutbound(raw)).asJsonObject
            val settings = converted.getAsJsonObject("settings")
            assertFalse(settings.has("servers"), protocol)
            assertFalse(settings.has("vnext"), protocol)
            val config = JsonParser.parseString(
                """{"log":{"loglevel":"warning"},"outbounds":[${converted}]}"""
            ).asJsonObject
            Files.writeString(output.resolve("$protocol.json"), config.toString())
        }
    }

    private fun convert(raw: String) =
        JsonParser.parseString(LegacyOutboundShape.convertOutbound(raw)).asJsonObject

    private fun assertFlat(
        outbound: com.google.gson.JsonObject,
        protocol: String,
        expected: Map<String, Any>
    ) {
        assertEquals(protocol, outbound.get("protocol").asString)
        val settings = outbound.getAsJsonObject("settings")
        assertFalse(settings.has("vnext"))
        assertFalse(settings.has("servers"))
        expected.forEach { (key, value) ->
            when (value) {
                is String -> assertEquals(value, settings.get(key).asString, "$protocol.$key")
                is Int -> assertEquals(value, settings.get(key).asInt, "$protocol.$key")
            }
        }
    }
}
