package com.shenava.offlineasr.telegram

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Re-arms the next local-wall-time occurrence after reboot, app update, wall-clock or timezone
 * changes, and exact-alarm permission changes. Stale/duplicate protection lives in DailySchedule.
 */
class DailyRestore : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" -> Unit
            else -> return
        }
        runCatching { DailyAlarms.reschedule(context.applicationContext) }
    }
}
