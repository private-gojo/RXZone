package dev.rxzone.one.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CoreOutboundBuilderVlessTest {
    @Test
    fun defaultsMissingOrBlankVlessEncryptionToNone() {
        assertEquals("none", CoreOutboundBuilder.vlessEncryption(null))
        assertEquals("none", CoreOutboundBuilder.vlessEncryption(""))
        assertEquals("none", CoreOutboundBuilder.vlessEncryption("   "))
    }

    @Test
    fun preservesExplicitVlessEncryption() {
        assertEquals("none", CoreOutboundBuilder.vlessEncryption("none"))
        assertEquals("mlkem768x25519plus.native.0rtt.key", CoreOutboundBuilder.vlessEncryption("mlkem768x25519plus.native.0rtt.key"))
    }
}
