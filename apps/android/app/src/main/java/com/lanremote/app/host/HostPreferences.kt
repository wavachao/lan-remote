package com.lanremote.app.host

import android.content.Context
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.security.RcSecurity

/**
 * Persists HostService configuration (fixed PIN, TCP port, TLS toggle, boot auto-start)
 * so the device can resume hosting automatically after reboot with a known PIN.
 */
object HostPreferences {
    private const val PREFS_NAME = "lan_remote_host_prefs"
    private const val KEY_AUTO_START_BOOT = "auto_start_boot"
    private const val KEY_HOST_PORT = "host_port"
    private const val KEY_HOST_PIN = "host_pin"
    private const val KEY_USE_TLS = "use_tls"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoStartOnBoot(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_START_BOOT, false)

    fun setAutoStartOnBoot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_START_BOOT, enabled).apply()
    }

    fun getPort(context: Context): Int =
        prefs(context).getInt(KEY_HOST_PORT, RcProtoConstants.DEFAULT_TCP_PORT)

    fun getUseTls(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USE_TLS, true)

    fun getOrCreatePin(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_HOST_PIN, null)?.takeIf { it.isNotBlank() }
        if (existing != null) {
            return existing
        }
        val fresh = RcSecurity.generatePin()
        p.edit().putString(KEY_HOST_PIN, fresh).apply()
        return fresh
    }

    fun saveConfig(
        context: Context,
        port: Int,
        pin: String,
        useTls: Boolean,
        autoStartOnBoot: Boolean? = null
    ) {
        val editor = prefs(context).edit()
            .putInt(KEY_HOST_PORT, port)
            .putString(KEY_HOST_PIN, pin)
            .putBoolean(KEY_USE_TLS, useTls)
        if (autoStartOnBoot != null) {
            editor.putBoolean(KEY_AUTO_START_BOOT, autoStartOnBoot)
        }
        editor.apply()
    }
}
