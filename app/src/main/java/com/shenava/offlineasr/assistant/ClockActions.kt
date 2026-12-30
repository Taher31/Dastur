package com.shenava.offlineasr.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import java.time.LocalDateTime
import java.time.ZoneId

/** Call only after confirming the resolved clock time or duration with the user. */
class ClockActions(private val activity: AppCompatActivity, private val report: (String) -> Unit) {
    fun timer(seconds: Int) {
        if (seconds !in 1..86400) return report("مدت تایمر باید بین یک ثانیه و ۲۴ ساعت باشد.")
        if (!handoff(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds))) {
            report("برنامه‌ای برای تنظیم تایمر پیدا نشد.")
        }
    }

    fun alarm(at: LocalDateTime) {
        val now = LocalDateTime.now()
        if (at <= now || at.second != 0 || at.nano != 0 || at.epoch() == null) {
            return report("این زمان گذشته یا نامعتبر است. روز و ساعت را دوباره مشخص کنید.")
        }
        // ACTION_SET_ALARM carries a time of day, not the date of a one-shot alarm.
        val today = now.toLocalDate().atTime(at.toLocalTime())
        val next = if (today > now) today else today.plusDays(1)
        if (at == next && handoff(Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, at.hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, at.minute))) return

        if (Build.VERSION.SDK_INT >= 31 && !activity.canSchedule()) {
            val settings = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${activity.packageName}"))
            runCatching { activity.startActivity(settings) }
            return report("زنگ ثبت نشد. دسترسی «زنگ‌ها و یادآورها» را فعال کنید و دوباره فرمان بدهید.")
        }
        if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 947)
            return report("زنگ ثبت نشد. اعلان‌ها را برای نمایش دکمهٔ قطع زنگ فعال کنید و دوباره فرمان بدهید.")
        }
        if (!activity.canShowControls()) {
            runCatching { activity.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)) }
            return report("زنگ ثبت نشد. اعلان زنگ‌های دستیار را فعال کنید و دوباره فرمان بدهید.")
        }
        report(if (activity.schedule(at)) "زنگ یک‌باره در دستیار ثبت شد."
            else "زنگ ثبت نشد. زمان و دسترسی زنگ‌ها را بررسی کنید.")
    }

    /**
     * «زنگ گوشی»: hands the time to the phone's own clock app (Samsung Clock, Google Clock…).
     * The system alarm form only stores a time of day, never a date — when the requested day is
     * not the very next occurrence of that hour the user is told to double-check the day.
     */
    fun systemAlarm(at: LocalDateTime) {
        val now = LocalDateTime.now()
        val today = now.toLocalDate().atTime(at.toLocalTime())
        val next = if (today > now) today else today.plusDays(1)
        val label = String.format(java.util.Locale.US, "%02d:%02d", at.hour, at.minute)
        val opened = runCatching {
            activity.startActivity(Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, at.hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, at.minute)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false))
        }.isSuccess
        if (!opened) {
            report("برنامهٔ ساعت روی این گوشی باز نشد؛ از زنگ داخلی دستیار استفاده کن.")
        } else if (at == next) {
            report("در برنامهٔ ساعت گوشی باز شد؛ دکمهٔ ذخیره را بزن.")
        } else {
            report("در برنامهٔ ساعت، ساعت $label را ذخیره کن. ساعت گوشی فقط ساعت روز را نگه می‌دارد نه تاریخ؛ روز (${at.display().substringBefore('،')}) را خودت بررسی کن.")
        }
    }

    /** «هر شنبه ساعت هفت»: repeating internal alarm, confirmed by the caller first. */
    fun weekly(plan: Plan.Weekly) {
        if (plan.hour !in 0..23 || plan.minute !in 0..59 || plan.days.isEmpty()) {
            return report("زمان زنگ هفتگی نامعتبر است.")
        }
        if (Build.VERSION.SDK_INT >= 31 && !activity.canSchedule()) {
            val settings = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${activity.packageName}"))
            runCatching { activity.startActivity(settings) }
            return report("زنگ ثبت نشد. دسترسی «زنگ‌ها و یادآورها» را فعال کنید و دوباره فرمان بدهید.")
        }
        if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 947)
            return report("زنگ ثبت نشد. اعلان‌ها را برای نمایش دکمهٔ قطع زنگ فعال کنید و دوباره فرمان بدهید.")
        }
        if (!activity.canShowControls()) {
            runCatching { activity.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)) }
            return report("زنگ ثبت نشد. اعلان زنگ‌های دستیار را فعال کنید و دوباره فرمان بدهید.")
        }
        val alarm = WeeklyAlarms.add(activity, plan.hour, plan.minute, plan.days)
        val scheduled = WeeklyAlarms.schedule(activity, alarm)
        if (scheduled != null && scheduled.next != null) {
            report("زنگ هفتگی ${scheduled.label()} ثبت شد. نوبت بعد: ${scheduled.next.toString().replace('T', ' ')}")
        } else {
            WeeklyAlarms.remove(activity, alarm.id)
            report("زنگ ثبت نشد. زمان و دسترسی زنگ‌ها را بررسی کنید.")
        }
    }

    private fun handoff(intent: Intent): Boolean {
        val opened = runCatching {
            activity.startActivity(intent.putExtra(AlarmClock.EXTRA_SKIP_UI, false))
        }.isSuccess
        if (opened) report("درخواست به برنامهٔ ساعت فرستاده شد. زمان و ثبت نهایی را آنجا بررسی کنید.")
        return opened
    }
}

private const val CHANNEL = "dastur_alarms"
private const val RING = "ring"
private const val SNOOZE = "snooze"
private const val DISMISS = "dismiss"
private val Context.alarms get() = getSystemService(AlarmManager::class.java)!!
private val Context.pending get() = createDeviceProtectedStorageContext()
    .getSharedPreferences("alarm_times", Context.MODE_PRIVATE)
private fun Context.canSchedule() = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()

private fun Context.canShowControls(): Boolean {
    val manager = getSystemService(NotificationManager::class.java)!!
    manager.createNotificationChannel(NotificationChannel(
        CHANNEL, "زنگ‌های دستیار", NotificationManager.IMPORTANCE_HIGH
    ).apply { setSound(null, null) })
    val channel = manager.getNotificationChannel(CHANNEL) ?: return false
    return manager.areNotificationsEnabled() && channel.importance != NotificationManager.IMPORTANCE_NONE
}

// Reject missing or ambiguous local times at daylight-saving transitions.
private fun LocalDateTime.epoch(): Long? = ZoneId.systemDefault().rules.getValidOffsets(this)
    .singleOrNull()?.let { toInstant(it).toEpochMilli() }

private fun Context.operation(at: LocalDateTime, action: String): PendingIntent {
    val intent = Intent(this, AlarmRingService::class.java)
        .setAction(action).setData(Uri.parse("dastur:alarm/$at"))
    return if (action == RING) PendingIntent.getForegroundService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        else PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
}

@SuppressLint("ScheduleExactAlarm")
private fun Context.schedule(at: LocalDateTime): Boolean {
    val whenMs = at.epoch() ?: return false
    if (whenMs <= System.currentTimeMillis() || !canSchedule()) return false
    return runCatching {
        val show = PendingIntent.getActivity(this, 0, Intent(this, AlarmListActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        alarms.setAlarmClock(AlarmManager.AlarmClockInfo(whenMs, show), operation(at, RING))
        pending.edit().putBoolean(at.toString(), true).apply()
    }.isSuccess
}

private fun Context.cancelAlarm(at: LocalDateTime) {
    pending.edit().remove(at.toString()).apply()
    alarms.cancel(operation(at, RING))
}

private fun Context.times() = pending.all.keys.map { LocalDateTime.parse(it) }.sorted()

class AlarmRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
                "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED")) return
        for (at in context.times()) {
            if ((at.epoch() ?: 0L) <= System.currentTimeMillis()) context.cancelAlarm(at)
            else if (context.canSchedule()) context.schedule(at)
        }
        WeeklyAlarms.rescheduleAll(context)
    }
}

/** Also opened by the system's next-alarm chip. */
class AlarmListActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val upcoming = times()
        val weekly = WeeklyAlarms.all(this)
        val labels = upcoming.map { it.toString().replace('T', ' ') } + weekly.map {
            "${it.label()} • نوبت بعد: ${it.next?.toString()?.replace('T', ' ') ?: "—"}"
        }
        val dialog = AlertDialog.Builder(this).setTitle("زنگ‌های دستیار").setOnCancelListener { finish() }
        if (labels.isEmpty()) dialog.setMessage("زنگی در دستیار ثبت نشده است.")
        else dialog.setItems(labels.toTypedArray()) { _, i ->
            val cancel: () -> Unit = {
                if (i < upcoming.size) cancelAlarm(upcoming[i])
                else WeeklyAlarms.remove(this, weekly[i - upcoming.size].id)
                finish()
            }
            AlertDialog.Builder(this).setMessage("این زنگ لغو شود؟")
                .setPositiveButton("لغو زنگ") { _, _ -> cancel() }
                .setNegativeButton("بازگشت", null).setOnDismissListener { finish() }.show()
        }
        dialog.setNegativeButton("بستن") { _, _ -> finish() }.show()
    }
}

class AlarmRingService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { silence() }
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes).build()
    private var ringing: LocalDateTime? = null
    private var player: MediaPlayer? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val data = intent.dataString ?: run { stopSelf(startId); return START_NOT_STICKY }
        val at = LocalDateTime.parse(data.substringAfterLast('/'))
        val weeklyId = data.takeIf { it.startsWith("dastur://weekly/") }
            ?.removePrefix("dastur://weekly/")?.substringBeforeLast('/')
        if (intent.action == RING && (weeklyId != null || pending.contains(at.toString()))) {
            if (weeklyId != null) WeeklyAlarms.onRing(this, weeklyId) else pending.edit().remove(at.toString()).apply()
            if (canShowControls()) ring(at)
        } else if (at == ringing && (intent.action == SNOOZE || intent.action == DISMISS)) {
            if (intent.action == SNOOZE && !schedule(LocalDateTime.now().plusMinutes(5).withNano(0))) {
                Toast.makeText(this, "زنگ دوباره تنظیم نشد.", Toast.LENGTH_LONG).show()
                return START_NOT_STICKY
            }
            silence()
        }
        if (ringing == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun ring(at: LocalDateTime) {
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("زنگ دستیار").setContentText(at.toLocalTime().toString())
            .setCategory(Notification.CATEGORY_ALARM).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "قطع زنگ", operation(at, DISMISS)).build())
            .addAction(Notification.Action.Builder(null, "۵ دقیقه بعد", operation(at, SNOOZE)).build())
            .build()
        startForeground(701, notification)
        ringing = at
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 5 * 60_000L)
        audio.requestAudioFocus(focus)
        playTone(RingtoneManager.TYPE_ALARM)
    }

    private fun playTone(type: Int) {
        player?.release()
        val tone = MediaPlayer()
        player = tone
        fun failed() {
            if (player !== tone) return
            if (type == RingtoneManager.TYPE_ALARM) playTone(RingtoneManager.TYPE_NOTIFICATION)
            else Toast.makeText(this, "صدای زنگ پخش نشد.", Toast.LENGTH_LONG).show()
        }
        runCatching {
            tone.setAudioAttributes(attributes)
            tone.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
            tone.setDataSource(this, RingtoneManager.getDefaultUri(type))
            tone.isLooping = true
            tone.setOnErrorListener { _, _, _ -> failed(); true }
            tone.setOnPreparedListener { if (player === it) it.start() }
            tone.prepareAsync()
        }.onFailure { failed() }
    }

    private fun silence() {
        ringing = null
        handler.removeCallbacks(timeout)
        player?.release()
        player = null
        audio.abandonAudioFocusRequest(focus)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(timeout)
        player?.release()
        if (ringing != null) audio.abandonAudioFocusRequest(focus)
        player = null
        super.onDestroy()
    }
}
