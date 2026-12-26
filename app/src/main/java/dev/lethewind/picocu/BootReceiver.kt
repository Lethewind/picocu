package dev.lethewind.picocu

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Records boot completion timestamp so diagnostics can observe headset reboot cycles.
 * Note: Android automatically rebinds enabled AccessibilityServices after boot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val now = System.currentTimeMillis()
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(
                LanAuthManager.PREFS_NAME,
                Context.MODE_PRIVATE,
            )
            prefs.edit().putLong("last_boot_completed_ms", now).apply()
        }
        Log.i(TAG, "BOOT_COMPLETED received at $now; AccessibilityService will be bound by system")
    }

    companion object {
        private const val TAG = "PicoCU-Boot"
    }
}
