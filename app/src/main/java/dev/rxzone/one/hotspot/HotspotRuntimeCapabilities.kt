package dev.rxzone.one.hotspot

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build

/**
 * Reports hardware capabilities only. These flags do not imply that a third-party app
 * can configure or start the system tethering SoftAP.
 */
data class HotspotRuntimeCapabilities(
    val wifiDirectSupported: Boolean,
    val band24GhzSupported: Boolean,
    val band5GhzSupported: Boolean,
    val band6GhzSupported: Boolean,
    val staApConcurrencySupported: Boolean,
    val bridgedApConcurrencySupported: Boolean
) {
    val summary: String
        get() = buildList {
            add("Wi-Fi Direct: ${if (wifiDirectSupported) "supported" else "not reported"}")
            add("2.4 GHz: ${if (band24GhzSupported) "supported" else "not reported"}")
            add("5 GHz: ${if (band5GhzSupported) "supported" else "not reported"}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add("6 GHz: ${if (band6GhzSupported) "supported" else "not reported"}")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add("STA + AP: ${if (staApConcurrencySupported) "supported" else "not reported"}")
                add("Bridged AP: ${if (bridgedApConcurrencySupported) "supported" else "not reported"}")
            }
        }.joinToString(" · ")

    companion object {
        fun read(context: Context): HotspotRuntimeCapabilities {
            val packageManager = context.packageManager
            val wifiManager = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager

            return HotspotRuntimeCapabilities(
                wifiDirectSupported = packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT),
                band24GhzSupported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    wifiManager?.is24GHzBandSupported == true
                } else {
                    true
                },
                band5GhzSupported = wifiManager?.is5GHzBandSupported == true,
                band6GhzSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    wifiManager?.is6GHzBandSupported == true,
                staApConcurrencySupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    wifiManager?.isStaApConcurrencySupported == true,
                bridgedApConcurrencySupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    wifiManager?.isBridgedApConcurrencySupported == true
            )
        }
    }
}
