package dev.rxzone.one.ui.mobile.server

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.rxzone.one.R
import dev.rxzone.one.dto.entities.ProfileItem
import dev.rxzone.one.enums.EConfigType
import dev.rxzone.one.ui.mobile.compose.FormDropdownField
import dev.rxzone.one.ui.mobile.compose.FormTextField

class ServerSshActivity : BaseServerActivity() {

    override val serverConfigType: EConfigType = EConfigType.SSH

    @Composable
    override fun ScreenContent() {
        rememberCoroutineScope()
        val state = rememberSaveable(saver = ServerUiState.Saver) {
            ServerUiState.from(initialConfig)
        }.apply {
            configType = serverConfigType
        }

        ServerEditorScaffold(
            title = serverConfigType.toString(),
            onSaveClick = { saveServer(state) }
        ) {
            CommonBasicFields(state)
            FormTextField(
                stringResource(R.string.server_lab_ssh_username),
                state.username,
                { state.username = it }
            )
            FormTextField(
                stringResource(R.string.server_lab_ssh_password),
                state.password,
                { state.password = it },
                keyboardType = KeyboardType.Password,
                isError = state.isPasswordError
            )
            FormDropdownField(
                stringResource(R.string.server_lab_ssh_transport),
                state.sshTransport,
                listOf("direct", "payload", "proxy", "ssl", "ssl_payload", "ws", "ssl_ws"),
                { state.sshTransport = it }
            )

            if (state.sshTransport in setOf("payload", "proxy", "ssl_payload", "ws", "ssl_ws")) {
                FormTextField(
                    stringResource(R.string.server_lab_ssh_payload),
                    state.sshPayload,
                    { state.sshPayload = it }
                )
            }
            if (state.sshTransport == "proxy") {
                FormTextField(
                    stringResource(R.string.server_lab_ssh_proxy),
                    state.sshProxy,
                    { state.sshProxy = it }
                )
            }
            if (state.sshTransport in setOf("ssl", "ssl_payload", "ssl_ws")) {
                FormTextField(
                    stringResource(R.string.server_lab_ssh_sni),
                    state.sni,
                    { state.sni = it }
                )
            }
            if (state.sshTransport in setOf("payload", "proxy", "ssl_payload", "ws", "ssl_ws")) {
                FormTextField(
                    stringResource(R.string.server_lab_ssh_ws_host),
                    state.host,
                    { state.host = it }
                )
                FormTextField(
                    stringResource(R.string.server_lab_ssh_ws_path),
                    state.path,
                    { state.path = it }
                )
            }
            FormTextField(
                stringResource(R.string.server_lab_ssh_udpgw_port),
                state.sshUdpgwPort,
                { state.sshUdpgwPort = it },
                keyboardType = KeyboardType.Number
            )
            FormTextField(
                stringResource(R.string.server_lab_ssh_pool_size),
                state.sshPoolSize,
                { state.sshPoolSize = it },
                keyboardType = KeyboardType.Number
            )
            FormDropdownField(
                stringResource(R.string.server_lab_ssh_enhanced),
                if (state.sshEnhanced) "Enabled" else "Disabled",
                listOf("Disabled", "Enabled"),
                { state.sshEnhanced = it == "Enabled" }
            )
        }
    }

    override fun validateProtocolConfig(config: ProfileItem): Boolean {
        if (config.username.isNullOrBlank()) {
            viewModel.toast(R.string.server_lab_ssh_username)
            return false
        }
        if (config.password.isNullOrBlank()) {
            viewModel.toast(R.string.server_lab_ssh_password)
            return false
        }
        if ((config.sshUdpgwPort ?: 0) !in 1..65535) {
            viewModel.toast(R.string.server_lab_ssh_udpgw_port)
            return false
        }
        if ((config.sshPoolSize ?: 0) !in 1..4) {
            viewModel.toast(R.string.server_lab_ssh_pool_size)
            return false
        }
        val transport = config.sshTransport ?: "direct"
        if (transport == "proxy" && config.sshProxy.isNullOrBlank()) {
            viewModel.toast(R.string.server_lab_ssh_proxy)
            return false
        }
        if (transport in setOf("payload", "ssl_payload") && config.sshPayload.isNullOrBlank()) {
            viewModel.toast(R.string.server_lab_ssh_payload)
            return false
        }
        return true
    }
}
