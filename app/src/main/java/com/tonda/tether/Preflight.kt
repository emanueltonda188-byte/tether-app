package com.tonda.tether

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Pre-flight checks that run before Start. v1 only checked permissions —
 * on ColorOS, Wi-Fi Direct fails silently when Wi-Fi or Location is off,
 * and the app still claimed SHARING. v2 refuses to start until every row
 * below is green, and each failing row opens the exact Settings page that
 * fixes it.
 *
 * Each [Check] carries the Settings action that fixes it, or null when the
 * fix is a runtime permission request (handled by MainActivity).
 */
object Preflight {

    data class Check(
        val id: String,
        val title: String,
        val ok: Boolean,
        val hint: String,
        val settingsAction: String?,
    )

    fun check(context: Context): List<Check> {
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiOn = wifi?.isWifiEnabled == true

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val locationOn = lm != null &&
            (lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))

        val dataOn = isMobileDataOn(context)

        val permsOk = requiredPermissions().all {
            ContextCompat.checkSelfPermission(context, it) ==
                PackageManager.PERMISSION_GRANTED
        }

        return listOf(
            Check(
                id = "wifi",
                title = "Wi-Fi is on",
                ok = wifiOn,
                hint = if (wifiOn) "Wi-Fi is on — the group can be created"
                else "Wi-Fi Direct needs Wi-Fi switched on — tap to open Wi-Fi settings",
                settingsAction = Settings.ACTION_WIFI_SETTINGS,
            ),
            Check(
                id = "location",
                title = "Location is on",
                ok = locationOn,
                hint = if (locationOn) "Location is on — Wi-Fi Direct can scan"
                else "ColorOS silently fails Wi-Fi Direct with Location off — tap to open Location settings",
                settingsAction = Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            ),
            Check(
                id = "data",
                title = "Mobile data is on",
                ok = dataOn,
                hint = if (dataOn) "Mobile data is on — there is something to share"
                else "The proxy has nothing to share without mobile data — tap to open data settings",
                settingsAction = Settings.ACTION_DATA_USAGE_SETTINGS,
            ),
            Check(
                id = "permissions",
                title = "Permissions granted",
                ok = permsOk,
                hint = if (permsOk) "Location + nearby-devices permission granted"
                else "Tether needs location + nearby-devices permission — tap to allow",
                settingsAction = null,
            ),
        )
    }

    fun requiredPermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_WIFI_STATE,
            Manifest.permission.CHANGE_WIFI_STATE,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.NEARBY_WIFI_DEVICES
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        return list.toTypedArray()
    }

    /**
     * Is the mobile-data switch on? Tries TelephonyManager first (API 26+);
     * on builds where that call needs a permission we do not hold it throws
     * SecurityException, so the global "mobile_data" setting is the
     * fallback. If neither can be read, assume on rather than blocking the
     * user on a check we could not perform.
     */
    private fun isMobileDataOn(context: Context): Boolean {
        try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            if (tm != null) return tm.isDataEnabled
        } catch (_: SecurityException) {
            // Fall through to the Settings.Global check below.
        } catch (_: Exception) {
            // Fall through to the Settings.Global check below.
        }
        return try {
            // NOTE: Settings.Global.MOBILE_DATA is a @hide constant — it is
            // not in the public SDK, so referencing it fails the compile.
            // The literal value is "mobile_data" (AOSP Settings provider).
            Settings.Global.getInt(
                context.contentResolver, "mobile_data", 1
            ) == 1
        } catch (_: Exception) {
            true
        }
    }
}
