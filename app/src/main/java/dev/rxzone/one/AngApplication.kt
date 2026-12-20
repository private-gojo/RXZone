package dev.rxzone.one

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import dev.rxzone.one.AppConfig.ANG_PACKAGE
import dev.rxzone.one.handler.AppLocaleManager
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.handler.SettingsManager
import dev.rxzone.one.hotspot.HotspotCredentialStore
import dev.rxzone.one.ui.mobile.compose.ThemeManager

class AngApplication : Application() {
    companion object {
        lateinit var application: AngApplication
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        // AppCompat reads the system locale from this context on Android 12 and earlier.
        super.attachBaseContext(base)
        application = this
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        MmkvManager.initialize(this)
        HotspotCredentialStore.initialize(this)

        AppLocaleManager.initialize(this)

        // Initialize WorkManager with the custom configuration
        WorkManager.initialize(this, workManagerConfiguration)

        // Ensure critical preference defaults are present in MMKV early
        SettingsManager.initApp(this)

        // Initialize theme state from MMKV
        ThemeManager.refresh()
    }
}
