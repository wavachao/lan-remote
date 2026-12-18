package com.lanremote.app.host

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Automatically starts [HostService] after device reboot (or package upgrade) when enabled,
 * using the persisted fixed PIN and port so headless / broken-screen phones remain reachable.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        if (!HostPreferences.isAutoStartOnBoot(context)) {
            return
        }
        val port = HostPreferences.getPort(context)
        val pin = HostPreferences.getOrCreatePin(context)
        val useTls = HostPreferences.getUseTls(context)
        Log.i(TAG, "Auto-starting HostService on $action (port=$port, tls=$useTls)")
        runCatching {
            ContextCompat.startForegroundService(
                context,
                HostService.startIntent(
                    context = context,
                    port = port,
                    pin = pin,
                    useTls = useTls
                )
            )
        }.onFailure { err ->
            Log.e(TAG, "Failed to auto-start HostService on $action: ${err.message}", err)
        }
    }

    companion object {
        private const val TAG = "BootCompletedReceiver"
    }
}
