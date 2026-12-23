package dev.rxzone.one.core

import dev.rxzone.one.dto.entities.ProfileItem
import dev.rxzone.one.handler.SettingsManager
import dev.rxzone.one.service.CoreVpnService
import org.json.JSONObject

object SshNativeBridge {
    @Volatile
    private var libraryLoaded = false

    private fun ensureLoaded() {
        if (libraryLoaded) return
        synchronized(this) {
            if (libraryLoaded) return
            System.loadLibrary("rx_ssh_core")
            libraryLoaded = true
        }
    }

    fun start(profile: ProfileItem, service: CoreVpnService): Int {
        ensureLoaded()
        val config = JSONObject()
            .put("host", profile.server.orEmpty())
            .put("port", profile.serverPort?.toIntOrNull() ?: 22)
            .put("username", profile.username.orEmpty())
            .put("password", profile.password.orEmpty())
            .put("transportMode", profile.sshTransport ?: "direct")
            .put("payload", profile.sshPayload.orEmpty())
            .put("proxy", profile.sshProxy.orEmpty())
            .put("sni", profile.sni.orEmpty())
            .put("wsHost", profile.host.orEmpty())
            .put("wsPath", profile.path?.takeIf { it.isNotBlank() } ?: "/")
            .put("udpgwPort", profile.sshUdpgwPort ?: 7300)
            .put("poolSize", profile.sshPoolSize ?: 1)
            .put("udpMtu", SettingsManager.getVpnMtu())
            .put("enhanced", profile.sshEnhanced == true)
            .put("knownHostsPath", java.io.File(service.filesDir, "ssh_known_hosts").absolutePath)
        return nativeStart(config.toString(), service)
    }

    fun stop() {
        if (libraryLoaded) nativeStop()
    }

    fun rebind() {
        if (libraryLoaded) nativeRebind()
    }

    fun statsSummary(): String = if (libraryLoaded) nativeGetStats() else ""

    fun connectInfo(): String = if (libraryLoaded) nativeGetConnectInfo() else ""

    fun drainLogs(): String = if (libraryLoaded) nativeDrainLogs() else ""

    @JvmStatic
    private external fun nativeStart(configJson: String, service: CoreVpnService): Int

    @JvmStatic
    private external fun nativeStop()

    @JvmStatic
    private external fun nativeRebind()

    @JvmStatic
    private external fun nativeGetConnectInfo(): String

    @JvmStatic
    private external fun nativeGetStats(): String

    @JvmStatic
    private external fun nativeDrainLogs(): String
}
