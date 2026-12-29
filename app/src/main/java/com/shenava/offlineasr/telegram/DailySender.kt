package com.shenava.offlineasr.telegram

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot foreground service started by the exact alarm. The due occurrence is claimed
 * atomically before any network activity, the next local-wall-time alarm is already armed, and
 * the service always stops itself. If a send was issued but not confirmed, the result is recorded
 * as UNCERTAIN and is never retried automatically (prevents duplicate sends).
 */
class DailySender : Service(), TelegramSession.Listener {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "dastur-telegram-daily") }
    private val busy = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val verifyStarted = AtomicBoolean(false)
    private val sendStarted = AtomicBoolean(false)

    @Volatile private var activeToken: String? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val timeout = Runnable {
        if (finished.get()) return@Runnable
        if (sendStarted.get()) {
            complete(
                DailyOutcome.UNCERTAIN,
                "پاسخ تلگرام در زمان مقرر نرسید؛ برای جلوگیری از ارسال تکراری تلاش خودکار انجام نمی‌شود.",
            )
        } else {
            complete(DailyOutcome.FAILED, "زمان انتظار برای آماده‌شدن تلگرام تمام شد؛ ارسالی انجام نشد.")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != DailyAlarms.ACTION_SEND) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Must happen promptly on every start, before any slow work.
        startInForeground()
        if (!busy.compareAndSet(false, true)) {
            // An occurrence is already being handled in this service instance.
            return START_NOT_STICKY
        }
        acquireWakeLock()
        val app = applicationContext
        val token = intent.getStringExtra(DailyAlarms.EXTRA_TOKEN)
        val dueAtMs = intent.getLongExtra(DailyAlarms.EXTRA_DUE_AT, -1L)
        val key = intent.getStringExtra(DailyAlarms.EXTRA_KEY)
        val nowMs = System.currentTimeMillis()
        worker.execute {
            val outcome = runCatching {
                DailyAlarms.claim(app, token, dueAtMs, key, nowMs)
            }.getOrElse {
                main.post { complete(DailyOutcome.FAILED, "بررسی زمان‌بندی ممکن نشد.") }
                return@execute
            }
            when (outcome) {
                DailyAlarms.ClaimOutcome.Disabled -> main.post { complete(null, "") }
                DailyAlarms.ClaimOutcome.Stale -> {
                    DailyAlarms.ensureScheduledIfMissing(app)
                    main.post { complete(null, "") }
                }
                DailyAlarms.ClaimOutcome.Duplicate -> main.post { complete(null, "") }
                is DailyAlarms.ClaimOutcome.Claimed -> {
                    val cfg = outcome.config
                    activeToken = token
                    main.post {
                        if (finished.get()) return@post
                        main.postDelayed(timeout, READY_TIMEOUT_MS)
                        startSending(cfg)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startSending(cfg: DailyConfig) {
        claimedConfigSnapshot = cfg
        val app = applicationContext
        if (!DailyAlarms.isCurrentToken(app, activeToken)) {
            complete(null, "")
            return
        }
        if (cfg.senderUserId <= 0L || cfg.recipientUserId <= 0L || cfg.recipientChatId <= 0L) {
            complete(DailyOutcome.FAILED, "تنظیمات فرستنده یا گیرنده کامل نیست.")
            return
        }
        val file = File(cfg.filePath)
        if (cfg.filePath.isBlank() || !file.isFile || file.length() != cfg.fileSize || file.length() <= 0L) {
            complete(DailyOutcome.FAILED, "فایل کپی‌شده در حافظهٔ برنامه پیدا نشد یا تغییریافته است.")
            return
        }
        TelegramSession.register(app, this)
    }

    override fun onStatus(status: TelegramStatus) {
        if (finished.get()) return
        when (status.stage) {
            TelegramStage.READY -> {
                // Only use the verified snapshot that was claimed for this occurrence.
                if (!DailyAlarms.isCurrentToken(applicationContext, activeToken)) {
                    complete(null, "")
                    return
                }
                if (!verifyStarted.compareAndSet(false, true)) return
                val claimed = claimedConfigSnapshot ?: run {
                    complete(DailyOutcome.FAILED, "تنظیمات ارسال در دسترس نیست.")
                    return
                }
                TelegramSession.verifySenderAndRecipient(claimed) { error ->
                    if (finished.get()) return@verifySenderAndRecipient
                    if (error != null) {
                        complete(DailyOutcome.FAILED, error)
                        return@verifySenderAndRecipient
                    }
                    if (!DailyAlarms.isCurrentToken(applicationContext, activeToken)) {
                        complete(null, "")
                        return@verifySenderAndRecipient
                    }
                    if (sendStarted.compareAndSet(false, true)) {
                        // Uploading a large fixed file can legitimately take longer than login.
                        main.removeCallbacks(timeout)
                        main.postDelayed(timeout, UPLOAD_TIMEOUT_MS)
                        TelegramSession.sendDocument(claimed.recipientChatId, claimed.filePath) { result ->
                            if (finished.get()) return@sendDocument
                            when (result) {
                                is SendResult.Succeeded ->
                                    complete(DailyOutcome.SUCCESS, "ارسال شد (شناسهٔ پیام: ${result.messageId}).")
                                is SendResult.Failed ->
                                    complete(DailyOutcome.FAILED, result.reason)
                                is SendResult.Uncertain ->
                                    complete(DailyOutcome.UNCERTAIN, result.reason)
                            }
                        }
                    }
                }
            }
            TelegramStage.NO_CREDENTIALS ->
                complete(DailyOutcome.FAILED, "اطلاعات ورود تلگرام موجود نیست؛ دوباره وارد شوید.")
            TelegramStage.LOGGED_OUT ->
                complete(DailyOutcome.FAILED, "از حساب تلگرام خارج شده‌اید.")
            TelegramStage.ERROR ->
                complete(DailyOutcome.FAILED, status.message ?: "خطای تلگرام.")
            TelegramStage.UNSUPPORTED ->
                complete(DailyOutcome.FAILED, status.message ?: "وضعیت حساب تلگرام پشتیبانی نمی‌شود.")
            TelegramStage.WAIT_PHONE, TelegramStage.WAIT_CODE, TelegramStage.WAIT_PASSWORD ->
                complete(DailyOutcome.FAILED, "نشست تلگرام معتبر نیست؛ برنامه را باز کنید و دوباره وارد شوید.")
            TelegramStage.STARTING -> Unit
        }
    }

    /** Immutable snapshot captured on the main thread before TelegramSession is registered. */
    private var claimedConfigSnapshot: DailyConfig? = null

    private fun complete(outcome: String?, detail: String) {
        if (!finished.compareAndSet(false, true)) return
        main.removeCallbacks(timeout)
        val app = applicationContext
        val token = activeToken
        if (outcome != null && !token.isNullOrBlank()) {
            runCatching { DailyAlarms.recordOutcome(app, token, outcome, detail, System.currentTimeMillis()) }
        }
        runCatching { TelegramSession.unregister(this) }
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    override fun onDestroy() {
        main.removeCallbacks(timeout)
        if (busy.get() && !finished.compareAndSet(false, true)) {
            // complete() already handled the normal path.
        } else if (busy.get()) {
            val outcome = if (sendStarted.get()) DailyOutcome.UNCERTAIN else DailyOutcome.FAILED
            val detail = if (sendStarted.get()) {
                "سرویس پیش از تأیید ارسال متوقف شد؛ برای جلوگیری از ارسال تکراری تلاش خودکار انجام نمی‌شود."
            } else {
                "سرویس پیش از ارسال متوقف شد."
            }
            activeToken?.let { token ->
                runCatching { DailyAlarms.recordOutcome(applicationContext, token, outcome, detail, System.currentTimeMillis()) }
            }
        }
        runCatching { TelegramSession.unregister(this) }
        releaseWakeLock()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dastur:telegram-daily")
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ارسال روزانه فایل در تلگرام",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "وضعیت ارسال روزانهٔ فایل از طریق حساب شخصی تلگرام"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun startInForeground() {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, TelegramActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("ارسال روزانه فایل در تلگرام")
            .setContentText("در حال بررسی و ارسال فایل زمان‌بندی‌شده…")
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private companion object {
        const val CHANNEL_ID = "dastur_telegram_daily"
        const val NOTIFICATION_ID = 0x7E1E
        const val READY_TIMEOUT_MS = 120_000L
        const val UPLOAD_TIMEOUT_MS = 15L * 60L * 1000L
        const val WAKE_LOCK_TIMEOUT_MS = 16L * 60L * 1000L
    }
}
