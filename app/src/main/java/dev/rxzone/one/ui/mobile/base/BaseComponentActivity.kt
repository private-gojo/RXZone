package dev.rxzone.one.ui.mobile.base

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import dev.rxzone.one.handler.AppLocaleManager
import dev.rxzone.one.ui.mobile.compose.AppTheme

private const val UI_DENSITY_SCALE = 0.85f

abstract class BaseComponentActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLocaleManager.onActivityCreated(this)
        enableEdgeToEdge()
        setContent {
            val deviceDensity = LocalDensity.current
            val compactDensity = Density(
                deviceDensity.density * UI_DENSITY_SCALE,
                deviceDensity.fontScale
            )
            CompositionLocalProvider(LocalDensity provides compactDensity) {
                AppTheme {
                    ScreenContent()
                }
            }
        }
    }

    @Composable
    protected abstract fun ScreenContent()
}