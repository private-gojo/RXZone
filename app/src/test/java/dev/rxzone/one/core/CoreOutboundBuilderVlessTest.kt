package dev.rxzone.one.core

import dev.rxzone.one.dto.V2rayConfig
import dev.rxzone.one.dto.entities.ProfileItem
import dev.rxzone.one.enums.EConfigType
import dev.rxzone.one.enums.NetworkType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CoreOutboundBuilderVlessTest {

    private fun buildVless(encryption: String?): V2rayConfig.OutboundBean {
        val profile = ProfileItem.create(EConfigType.VLESS).apply {
            server = "vless.example.com"
            serverPort = "443"
            password = "12345678-1234-1234-1234-1234567890ab"
            method = encryption
            network = NetworkType.WS.type
            security = "none"
            path = "/ws"
        }
        val builder = CoreOutboundBuilder::class.java.getDeclaredMethod(
            "toOutboundVless",
            ProfileItem::class.java
        ).apply { isAccessible = true }
        return builder.invoke(CoreOutboundBuilder, profile) as V2rayConfig.OutboundBean
    }

    @Test
    fun blankEncryptionDefaultsToNoneForManualProfiles() {
        assertEquals("none", buildVless("").settings?.encryption)
        assertEquals("none", buildVless(null).settings?.encryption)
    }

    @Test
    fun explicitEncryptionIsPreserved() {
        val encryption = "mlkem768x25519plus.native.0rtt.key"
        assertEquals(encryption, buildVless(encryption).settings?.encryption)
    }
}
