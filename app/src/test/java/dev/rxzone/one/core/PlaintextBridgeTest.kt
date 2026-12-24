package dev.rxzone.one.core

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.tencent.mmkv.MMKV
import dev.rxzone.one.dto.V2rayConfig
import dev.rxzone.one.dto.entities.ProfileItem
import dev.rxzone.one.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.nio.file.Files
import java.nio.file.Path

class PlaintextBridgeTest {
    private val gson = Gson()

    @Test
    fun eligibleVlessAndTrojanAcrossSupportedTransportsAndSecurityValues() {
        listOf("vless", "trojan").forEach { protocol ->
            listOf("ws", "httpupgrade", "xhttp").forEach { network ->
                listOf(null, "", "none").forEach { security ->
                    val encryptions = if (protocol == "vless") listOf(null, "", "none") else listOf("none")
                    encryptions.forEach { encryption ->
                        val (profile, outbound) = fixture(
                            protocol,
                            network,
                            security = security,
                            encryption = encryption
                        )
                        assertTrue(
                            PlaintextBridge.markEligible(profile, outbound, true),
                            "$protocol/$network/$security/$encryption"
                        )
                    }
                }
            }
        }
    }

    @Test
    fun ineligibleProfilesRemainSerializedUnchanged() {
        val cases = mutableListOf<Pair<ProfileItem, V2rayConfig.OutboundBean>>()
        cases += fixture("vless", "ws", security = "tls")
        cases += fixture("vless", "ws", security = "reality")
        cases += fixture("vmess", "ws")
        cases += fixture("shadowsocks", "ws")
        cases += fixture("vless", "ws", encryption = "aes-128-gcm")
        listOf(
            "10.0.0.1", "172.16.0.1", "192.168.1.1", "127.0.0.1",
            "169.254.1.1", "::1", "fe80::1", "fc00::1"
        ).forEach { cases += fixture("vless", "ws", address = it) }
        cases += fixture("vless", "ws").let { (p, o) -> p.apply { browserDialerMode = "chromium" } to o }
        cases += fixture("vless", "tcp")
        cases += fixture("vless", "ws", configType = EConfigType.CUSTOM)
        cases += fixture("vless", "ws", configType = EConfigType.CUSTOM_OUTBOUND)

        cases.forEachIndexed { index, (profile, outbound) ->
            val before = gson.toJson(outbound)
            assertFalse(PlaintextBridge.markEligible(profile, outbound, true), "case $index")
            PlaintextBridge.apply(mutableListOf(outbound))
            assertEquals(before, gson.toJson(outbound), "case $index must remain unchanged")
        }

        val (profile, outbound) = fixture("vless", "ws")
        assertFalse(PlaintextBridge.markEligible(profile, outbound, false), "session Browser Dialer gate")
    }

    @Test
    fun fillsBlankHostAndPreservesExplicitFrontingHostAndTransportOptions() {
        val (profile, outbound) = fixture("vless", "ws", address = "origin.example")
        outbound.tag = "main"
        outbound.mux?.enabled = true
        outbound.streamSettings?.finalmask = "mask-value"
        outbound.streamSettings?.sockopt = V2rayConfig.OutboundBean.StreamSettingsBean.SockoptBean(
            domainStrategy = "UseIP",
            dialerProxy = "next-hop",
            happyEyeballs = V2rayConfig.OutboundBean.StreamSettingsBean.HappyEyeballsBean(
                prioritizeIPv6 = true,
                interleave = 2
            )
        )
        assertTrue(PlaintextBridge.markEligible(profile, outbound, true))
        val outbounds = mutableListOf(outbound)
        PlaintextBridge.apply(outbounds)

        assertEquals(2, outbounds.size)
        assertEquals("origin.example", outbound.streamSettings?.wsSettings?.host)
        assertEquals("/ws", outbound.streamSettings?.wsSettings?.path)
        assertEquals(true, outbound.mux?.enabled)
        assertEquals("mask-value", outbound.streamSettings?.finalmask)
        assertEquals(PlaintextBridge.PLACEHOLDER_ADDRESS, outbound.settings?.address)
        assertEquals(443, outbound.settings?.port)
        assertEquals("rxz-bare-main", outbound.streamSettings?.sockopt?.dialerProxy)

        val bridgeSockopt = outbounds.last().streamSettings?.sockopt
        assertEquals("UseIP", bridgeSockopt?.domainStrategy)
        assertEquals("next-hop", bridgeSockopt?.dialerProxy)
        assertEquals(true, bridgeSockopt?.happyEyeballs?.prioritizeIPv6)
        assertEquals("origin.example:443", outbounds.last().settings?.redirect)

        val (frontedProfile, frontedOutbound) = fixture("trojan", "httpupgrade", address = "origin.example")
        frontedOutbound.streamSettings?.httpupgradeSettings?.host = "cdn.example"
        assertTrue(PlaintextBridge.markEligible(frontedProfile, frontedOutbound, true))
        PlaintextBridge.apply(mutableListOf(frontedOutbound))
        assertEquals("cdn.example", frontedOutbound.streamSettings?.httpupgradeSettings?.host)

        val (upgradeProfile, upgradeOutbound) = fixture("trojan", "httpupgrade", address = "upgrade.example")
        assertTrue(PlaintextBridge.markEligible(upgradeProfile, upgradeOutbound, true))
        PlaintextBridge.apply(mutableListOf(upgradeOutbound))
        assertEquals("upgrade.example", upgradeOutbound.streamSettings?.httpupgradeSettings?.host)
    }

    @Test
    fun bracketsIpv6HostAndRedirectTarget() {
        val (profile, outbound) = fixture("vless", "xhttp", address = "2001:db8::10")
        assertTrue(PlaintextBridge.markEligible(profile, outbound, true))
        val outbounds = mutableListOf(outbound)
        PlaintextBridge.apply(outbounds)
        assertEquals("[2001:db8::10]", outbound.streamSettings?.xhttpSettings?.host)
        assertEquals("[2001:db8::10]:443", outbounds.last().settings?.redirect)
    }

    @Test
    fun appendsMultipleChainAndPolicyMembersAfterExistingOutboundsWithoutSelectorMatches() {
        val outbounds = mutableListOf<V2rayConfig.OutboundBean>()
        repeat(3) { index ->
            val (profile, outbound) = fixture("vless", "ws", address = "node" + index + ".example")
            outbound.streamSettings?.sockopt = V2rayConfig.OutboundBean.StreamSettingsBean.SockoptBean(
                dialerProxy = if (index == 0) "proxy-next-hop" else null
            )
            assertTrue(PlaintextBridge.markEligible(profile, outbound, true))
            // The production chain/policy handlers re-tag these same outbound instances.
            outbound.tag = "proxy-group-" + (index + 1)
            outbounds.add(outbound)
        }
        val originalOrder = outbounds.map { it.tag }
        PlaintextBridge.apply(outbounds, listOf("proxy-group-"))
        assertEquals(originalOrder, outbounds.take(3).map { it.tag })
        assertEquals(6, outbounds.size)
        assertTrue(outbounds.drop(3).all { PlaintextBridge.isBridgeTag(it.tag) })
        assertTrue(outbounds.drop(3).none { bridge -> bridge.tag.startsWith("proxy-group-") })
        assertEquals("proxy-next-hop", outbounds[3].streamSettings?.sockopt?.dialerProxy)
    }

    @Test
    fun transientMarkerIsNotSerializedAndProductionProxyStatsFilterExcludesBridgeTags() {
        val (profile, outbound) = fixture("vless", "ws")
        assertTrue(PlaintextBridge.markEligible(profile, outbound, true))
        assertFalse(gson.toJson(outbound).contains("plaintextBridgeEligible"))

        // NotificationManager uses this exact predicate before accumulating proxy stats.
        assertFalse(PlaintextBridge.isProxyTrafficTag("rxz-bare-proxy"))
        assertFalse(PlaintextBridge.isProxyTrafficTag("direct"))
        assertFalse(PlaintextBridge.isProxyTrafficTag("blocked"))
        assertTrue(PlaintextBridge.isProxyTrafficTag("proxy"))
        assertTrue(PlaintextBridge.isProxyTrafficTag("subscription-custom-tag"))
    }

    @Test
    fun writesRuntimeConfigsUsingTheRealCoreOutboundBuilderAndBridge() {
        val storage = Mockito.mock(MMKV::class.java)
        Mockito.`when`(storage.decodeBool(Mockito.anyString(), Mockito.anyBoolean())).thenReturn(false)
        Mockito.`when`(storage.decodeString(Mockito.anyString(), Mockito.anyString()))
            .thenAnswer { invocation -> invocation.getArgument<String>(1) }

        val profile = ProfileItem.create(EConfigType.VLESS).apply {
            server = "rxz-bridge.test"
            serverPort = "19081"
            password = "00000000-0000-4000-8000-000000000001"
            method = "none"
            network = "ws"
            host = "bridge.test"
            path = "/ws"
            security = null
        }

        Mockito.mockStatic(MMKV::class.java).use { mmkvStatic ->
            mmkvStatic.`when`<MMKV> { MMKV.mmkvWithID(Mockito.anyString(), Mockito.anyInt()) }
                .thenReturn(storage)

            val positiveOutbound = CoreOutboundBuilder.convert(profile)
            assertNotNull(positiveOutbound)
            val positiveList = mutableListOf(positiveOutbound!!)
            assertTrue(PlaintextBridge.markEligible(profile, positiveOutbound, true))
            PlaintextBridge.apply(positiveList)

            val negativeProfile = profile.copy(server = "8.8.8.8", serverPort = "443")
            val negativeOutbound = CoreOutboundBuilder.convert(negativeProfile)
            assertNotNull(negativeOutbound)

            val output = Path.of(System.getenv("RXZ_RUNTIME_TEST_DIR") ?: "build/plaintext-bridge-runtime")
            Files.createDirectories(output)
            Files.writeString(output.resolve("client-positive.json"), gson.toJson(runtimeClientConfig(positiveList)))
            Files.writeString(output.resolve("client-negative.json"), gson.toJson(runtimeClientConfig(mutableListOf(negativeOutbound!!))))
        }
    }

    private fun runtimeClientConfig(outbounds: List<V2rayConfig.OutboundBean>): JsonObject =
        JsonObject().apply {
            add("log", JsonObject().apply { addProperty("loglevel", "warning") })
            add("inbounds", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("tag", "runtime-http-in")
                    addProperty("listen", "127.0.0.1")
                    addProperty("port", 10888)
                    addProperty("protocol", "http")
                    add("settings", JsonObject())
                })
            })
            add("outbounds", JsonArray().apply {
                outbounds.forEach { add(com.google.gson.JsonParser.parseString(gson.toJson(it))) }
            })
        }

    private fun fixture(
        protocol: String,
        network: String,
        address: String = "public.example",
        security: String? = null,
        encryption: String? = "none",
        configType: EConfigType = when (protocol) {
            "vless" -> EConfigType.VLESS
            "trojan" -> EConfigType.TROJAN
            "vmess" -> EConfigType.VMESS
            "shadowsocks" -> EConfigType.SHADOWSOCKS
            else -> EConfigType.VLESS
        }
    ): Pair<ProfileItem, V2rayConfig.OutboundBean> {
        val profile = ProfileItem.create(configType).apply {
            server = address
            serverPort = "443"
            method = encryption
            this.network = network
        }
        val stream = V2rayConfig.OutboundBean.StreamSettingsBean(network = network, security = security)
        when (network) {
            "ws" -> stream.wsSettings = V2rayConfig.OutboundBean.StreamSettingsBean.WsSettingsBean(path = "/ws")
            "httpupgrade" -> stream.httpupgradeSettings =
                V2rayConfig.OutboundBean.StreamSettingsBean.HttpupgradeSettingsBean(path = "/upgrade")
            "xhttp" -> stream.xhttpSettings =
                V2rayConfig.OutboundBean.StreamSettingsBean.XhttpSettingsBean(path = "/xhttp")
        }
        val outbound = V2rayConfig.OutboundBean(
            protocol = protocol,
            settings = V2rayConfig.OutboundBean.OutSettingsBean(address = address, port = 443, encryption = encryption),
            streamSettings = stream
        )
        return profile to outbound
    }
}
