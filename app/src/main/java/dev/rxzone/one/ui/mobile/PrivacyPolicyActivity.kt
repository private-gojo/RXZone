package dev.rxzone.one.ui.mobile

import android.webkit.WebView
import android.content.Context
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import dev.rxzone.one.R
import dev.rxzone.one.ui.mobile.base.BaseComponentActivity
import dev.rxzone.one.ui.mobile.compose.AppTopBar

class PrivacyPolicyActivity : BaseComponentActivity() {

    companion object {
        private var prewarmStarted = false

        fun prewarm(context: Context) {
            if (prewarmStarted) return
            prewarmStarted = true

            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.blockNetworkLoads = true
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        view.destroy()
                    }
                }
                loadUrl("about:blank")
            }
        }
    }

    @Composable
    override fun ScreenContent() {
        Scaffold(
            contentWindowInsets = WindowInsets(0),
            topBar = {
                AppTopBar(
                    title = stringResource(R.string.title_privacy_policy),
                    onBackClick = { finish() }
                )
            }
        ) { innerPadding ->
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.blockNetworkLoads = true
                        webViewClient = WebViewClient()
                        loadUrl("file:///android_asset/privacy_policy.html")
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )
        }
    }
}
