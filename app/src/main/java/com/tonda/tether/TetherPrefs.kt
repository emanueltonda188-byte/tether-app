package com.tonda.tether

import android.content.Context

/**
 * Tiny settings store (SharedPreferences). Settings in v2:
 *  - proxy port (default 8080)
 *  - auto-start on boot (default off)
 *  - share mode: "wifi" (Wi-Fi Direct group) or "usb" (USB + adb reverse)
 * Plus the ColorOS checklist state.
 */
class TetherPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("tether", Context.MODE_PRIVATE)

    var proxyPort: Int
        get() = prefs.getInt(KEY_PORT, 8080)
        set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean(KEY_AUTOSTART, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTOSTART, value).apply()

    /** "wifi" or "usb" — see [MODE_WIFI] / [MODE_USB]. */
    var shareMode: String
        get() = prefs.getString(KEY_MODE, MODE_WIFI) ?: MODE_WIFI
        set(value) = prefs.edit()
            .putString(KEY_MODE, if (value == MODE_USB) MODE_USB else MODE_WIFI)
            .apply()

    /** First-launch ColorOS checklist completed? */
    var colorOsSetupDone: Boolean
        get() = prefs.getBoolean(KEY_COLOROS_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_COLOROS_DONE, value).apply()

    companion object {
        const val MODE_WIFI = "wifi"
        const val MODE_USB = "usb"

        private const val KEY_PORT = "proxy_port"
        private const val KEY_AUTOSTART = "auto_start"
        private const val KEY_MODE = "share_mode"
        private const val KEY_COLOROS_DONE = "coloros_setup_done"
    }
}
