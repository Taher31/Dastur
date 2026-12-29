package com.shenava.offlineasr.assistant

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

data class WeeklyAlarm(
    val id: String,
    val hour: Int,
    val minute: Int,
    val days: List<DayOfWeek>,
    val next: LocalDateTime? = null,
) {
    val time: LocalTime get() = LocalTime.of(hour, minute)
    fun label(): String = days.joinToString("، ") { ClockParser.dayName(it) } + " " + "%02d:%02d".format(hour, minute)
}

/**
 * Repeating alarms on the internal alarm clock: one AlarmManager.setAlarmClock entry for the next
 * occurrence; [onRing] schedules the following week's occurrence. Records are device-protected so
 * the schedule survives reboot and time-zone changes.
 */
object WeeklyAlarms {
    private const val PREFS = "weekly_alarms"
    private const val KEY = "list"
    private const val PREFIX = "dastur://weekly/"

    private fun prefs(context: Context) =
        context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<WeeklyAlarm> =
        prefs(context).getStringSet(KEY, emptySet()).orEmpty().mapNotNull { row ->
            val p = row.split('|')
            if (p.size != 5) return@mapNotNull null
            val hour = p[1].toIntOrNull() ?: return@mapNotNull null
            val minute = p[2].toIntOrNull() ?: return@mapNotNull null
            val days = p[3].split(',').mapNotNull { runCatching { DayOfWeek.valueOf(it) }.getOrNull() }
            if (days.isEmpty()) return@mapNotNull null
            WeeklyAlarm(p[0], hour, minute, days, p[4].takeIf { it.isNotBlank() }?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() })
        }.sortedWith(compareBy({ it.hour }, { it.minute }))

    private fun write(context: Context, list: List<WeeklyAlarm>) {
        prefs(context).edit().putStringSet(
            KEY,
            list.map { "${it.id}|${it.hour}|${it.minute}|${it.days.joinToString(",")}|${it.next ?: ""}" }.toSet()
        ).apply()
    }

    fun add(context: Context, hour: Int, minute: Int, days: List<DayOfWeek>): WeeklyAlarm {
        val sorted = days.sortedBy { it.value }
        val alarm = WeeklyAlarm(UUID.randomUUID().toString(), hour, minute, sorted)
        val kept = all(context).filterNot { it.hour == hour && it.minute == minute && it.days == sorted }
        write(context, kept + alarm)
        return alarm
    }

    fun next(after: LocalDateTime, alarm: WeeklyAlarm): LocalDateTime {
        for (offset in 0..7) {
            val date = after.toLocalDate().plusDays(offset.toLong())
            if (date.dayOfWeek !in alarm.days) continue
            val at = date.atTime(alarm.hour, alarm.minute)
            if (at > after) return at
        }
        return after.toLocalDate().plusDays(7).atTime(alarm.hour, alarm.minute)
    }

    private fun ringIntent(context: Context, id: String, at: LocalDateTime): Intent =
        Intent(context, AlarmRingService::class.java).setAction("ring")
            .setData(Uri.parse("$PREFIX$id/${at.withSecond(0).withNano(0)}"))

    private fun ringPending(context: Context, id: String, at: LocalDateTime): PendingIntent =
        PendingIntent.getForegroundService(context, 0, ringIntent(context, id, at), PendingIntent.FLAG_IMMUTABLE)

    private fun showIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 0, Intent(context, AlarmListActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun canSchedule(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /** Schedules the next occurrence. Returns the updated record, or null when exact alarms are not allowed. */
    fun schedule(context: Context, alarm: WeeklyAlarm, after: LocalDateTime = LocalDateTime.now()): WeeklyAlarm? {
        if (!canSchedule(context)) return null
        val next = next(after, alarm)
        val ms = next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (ms <= System.currentTimeMillis()) return null
        val updated = alarm.copy(next = next)
        write(context, all(context).filterNot { it.id == alarm.id } + updated)
        val result = runCatching {
            context.getSystemService(AlarmManager::class.java)
                .setAlarmClock(AlarmManager.AlarmClockInfo(ms, showIntent(context)), ringPending(context, alarm.id, next))
        }.isSuccess
        return if (result) updated else null
    }

    fun remove(context: Context, id: String) {
        val alarm = all(context).firstOrNull { it.id == id } ?: return
        alarm.next?.let {
            runCatching {
                context.getSystemService(AlarmManager::class.java).cancel(ringPending(context, id, it))
            }
        }
        write(context, all(context).filterNot { it.id == id })
    }

    /** Called by the ring service: the current occurrence fired, schedule the next one. */
    fun onRing(context: Context, id: String): Boolean {
        val alarm = all(context).firstOrNull { it.id == id } ?: return false
        schedule(context, alarm, LocalDateTime.now().plusSeconds(30))
        return true
    }

    fun rescheduleAll(context: Context) {
        for (alarm in all(context)) schedule(context, alarm)
    }
}
