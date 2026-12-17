package dev.rxzone.one.ui.mobile

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.rxzone.one.R
import dev.rxzone.one.ui.TranslatorsActivity
import dev.rxzone.one.ui.mobile.base.BaseComponentActivity
import dev.rxzone.one.ui.mobile.compose.AppTopBar
import dev.rxzone.one.ui.mobile.compose.NavigationBarsSpacer
import dev.rxzone.one.ui.mobile.compose.PreferenceGroupHeader
import dev.rxzone.one.ui.mobile.compose.SettingsMenuItem
import dev.rxzone.one.ui.mobile.compose.VersionInfoBlock
import dev.rxzone.one.vm.AboutViewModel

class AboutActivity : BaseComponentActivity() {

    private val viewModel: AboutViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.post {
            if (!isFinishing) PrivacyPolicyActivity.prewarm(this)
        }
    }

    @Composable
    override fun ScreenContent() {
        AboutScreen(
            viewModel = viewModel,
            onBackClick = { finish() },
            onTranslatorsClick = {
                startActivity(Intent(this, TranslatorsActivity::class.java))
            },
            onOpenSourceLicensesClick = {
                startActivity(Intent(this, OpenSourceLicensesActivity::class.java))
            }
        )
    }
}

@Composable
fun AboutScreen(
    viewModel: AboutViewModel,
    onBackClick: () -> Unit,
    onTranslatorsClick: () -> Unit,
    onOpenSourceLicensesClick: () -> Unit
) {
    val context = LocalContext.current

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.title_about),
                onBackClick = onBackClick
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
        ) {
            PreferenceGroupHeader(title = stringResource(R.string.about_section_project))
            SettingsMenuItem(
                icon = painterResource(R.drawable.ic_source_code_24dp),
                title = stringResource(R.string.title_source_code),
                onClick = { viewModel.openSourceCodeUrl(context) }
            )
            SettingsMenuItem(
                icon = painterResource(R.drawable.ic_feedback_24dp),
                title = stringResource(R.string.title_pref_feedback),
                onClick = { viewModel.openIssuesUrl(context) }
            )
            SettingsMenuItem(
                icon = painterResource(R.drawable.ic_telegram_24dp),
                title = stringResource(R.string.title_tg_channel),
                onClick = { viewModel.openTelegramChannelUrl(context) }
            )
            PreferenceGroupHeader(title = stringResource(R.string.about_section_legal))
            SettingsMenuItem(
                icon = painterResource(R.drawable.ic_privacy_24dp),
                title = stringResource(R.string.title_privacy_policy),
                onClick = { context.startActivity(Intent(context, PrivacyPolicyActivity::class.java)) }
            )
            SettingsMenuItem(
                icon = painterResource(R.drawable.license_24px),
                title = stringResource(R.string.title_oss_license),
                subtitle = stringResource(R.string.summary_third_party_licenses),
                onClick = onOpenSourceLicensesClick
            )
            PreferenceGroupHeader(title = stringResource(R.string.about_section_credits))
            SettingsMenuItem(
                icon = painterResource(R.drawable.ic_translate_24dp),
                title = stringResource(R.string.title_translators),
                onClick = onTranslatorsClick
            )
            VersionInfoBlock(
                versionText = viewModel.versionText,
                appIdText = viewModel.appIdText
            )
            NavigationBarsSpacer()
        }
    }
}
