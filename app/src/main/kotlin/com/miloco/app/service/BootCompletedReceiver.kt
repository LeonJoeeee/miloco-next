package com.miloco.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.miloco.app.HostRuntime
import com.miloco.app.LocalRolePreference

/**
 * Restores `HostForegroundService` (`connectedDevice` type) automatically after power-outage reboot
 * ONLY when this device is configured as `HOME_HOST` (zero background startup on Companion phones!).
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (HostRuntime.savedRole(context) == LocalRolePreference.HOME_HOST) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, HostForegroundService::class.java),
                )
            }
        }
    }
}
