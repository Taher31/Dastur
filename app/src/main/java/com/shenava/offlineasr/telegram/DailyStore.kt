package com.shenava.offlineasr.telegram

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

/** Persistent daily-send configuration (no secrets). All access is serialized by [LOCK]. */
object DailyStore {
    internal val LOCK = Any()
    private const val PREFS = "telegram_daily"

    private const val K_ENABLED = "enabled"
    private const val K_HOUR = "hour"
    private const val K_MINUTE = "minute"
    private const val K_TOKEN = "token"
    private const val K_SENDER_ID = "sender_id"
    private const val K_SENDER_NAME = "sender_name"
    private const val K_SENDER_USERNAME = "sender_username"
    private const val K_RECIPIENT_CHAT = "recipient_chat"
    private const val K_RECIPIENT_USER = "recipient_user"
    private const val K_RECIPIENT_NAME = "recipient_name"
    private const val K_RECIPIENT_USERNAME = "recipient_username"
    private const val K_FILE_PATH = "file_path"
    private const val K_FILE_NAME = "file_name"
    private const val K_FILE_SIZE = "file_size"
    private const val K_FILE_SHA = "file_sha"
    private const val K_PENDING_MS = "pending_ms"
    private const val K_PENDING_KEY = "pending_key"
    private const val K_LAST_CLAIMED = "last_claimed"
    private const val K_LAST_ATTEMPT = "last_attempt"
    private const val K_LAST_OUTCOME = "last_outcome"
    private const val K_LAST_DETAIL = "last_detail"
    private const val K_LAST_SUCCESS = "last_success"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(context: Context): DailyConfig = synchronized(LOCK) { readLocked(context) }

    fun update(context: Context, transform: (DailyConfig) -> DailyConfig): DailyConfig =
        synchronized(LOCK) {
            val updated = transform(readLocked(context))
            writeLocked(context, updated)
            updated
        }

    internal fun readLocked(context: Context): DailyConfig {
        val p = prefs(context)
        return DailyConfig(
            enabled = p.getBoolean(K_ENABLED, false),
            hour = p.getInt(K_HOUR, 9).coerceIn(0, 23),
            minute = p.getInt(K_MINUTE, 0).coerceIn(0, 59),
            scheduleToken = p.getString(K_TOKEN, null)?.takeIf { it.isNotBlank() },
            senderUserId = p.getLong(K_SENDER_ID, 0L),
            senderName = p.getString(K_SENDER_NAME, "").orEmpty(),
            senderUsername = p.getString(K_SENDER_USERNAME, null)?.takeIf { it.isNotBlank() },
            recipientChatId = p.getLong(K_RECIPIENT_CHAT, 0L),
            recipientUserId = p.getLong(K_RECIPIENT_USER, 0L),
            recipientName = p.getString(K_RECIPIENT_NAME, "").orEmpty(),
            recipientUsername = p.getString(K_RECIPIENT_USERNAME, null)?.takeIf { it.isNotBlank() },
            filePath = p.getString(K_FILE_PATH, "").orEmpty(),
            fileName = p.getString(K_FILE_NAME, "").orEmpty(),
            fileSize = p.getLong(K_FILE_SIZE, 0L),
            fileSha256 = p.getString(K_FILE_SHA, "").orEmpty(),
            pendingOccurrenceMs = if (p.contains(K_PENDING_MS)) p.getLong(K_PENDING_MS, 0L) else null,
            pendingOccurrenceKey = p.getString(K_PENDING_KEY, null)?.takeIf { it.isNotBlank() },
            lastClaimedKey = p.getString(K_LAST_CLAIMED, null)?.takeIf { it.isNotBlank() },
            lastAttemptAtMs = p.getLong(K_LAST_ATTEMPT, 0L),
            lastOutcome = p.getString(K_LAST_OUTCOME, "").orEmpty(),
            lastOutcomeDetail = p.getString(K_LAST_DETAIL, "").orEmpty(),
            lastSuccessAtMs = p.getLong(K_LAST_SUCCESS, 0L),
        )
    }

    internal fun writeLocked(context: Context, cfg: DailyConfig) {
        val editor = prefs(context).edit()
            .putBoolean(K_ENABLED, cfg.enabled)
            .putInt(K_HOUR, cfg.hour.coerceIn(0, 23))
            .putInt(K_MINUTE, cfg.minute.coerceIn(0, 59))
            .putLong(K_SENDER_ID, cfg.senderUserId)
            .putString(K_SENDER_NAME, cfg.senderName)
            .putLong(K_RECIPIENT_CHAT, cfg.recipientChatId)
            .putLong(K_RECIPIENT_USER, cfg.recipientUserId)
            .putString(K_RECIPIENT_NAME, cfg.recipientName)
            .putString(K_FILE_PATH, cfg.filePath)
            .putString(K_FILE_NAME, cfg.fileName)
            .putLong(K_FILE_SIZE, cfg.fileSize)
            .putString(K_FILE_SHA, cfg.fileSha256)
            .putString(K_LAST_CLAIMED, cfg.lastClaimedKey)
            .putLong(K_LAST_ATTEMPT, cfg.lastAttemptAtMs)
            .putString(K_LAST_OUTCOME, cfg.lastOutcome)
            .putString(K_LAST_DETAIL, cfg.lastOutcomeDetail)
            .putLong(K_LAST_SUCCESS, cfg.lastSuccessAtMs)
        putOrRemove(editor, K_TOKEN, cfg.scheduleToken)
        putOrRemove(editor, K_SENDER_USERNAME, cfg.senderUsername)
        putOrRemove(editor, K_RECIPIENT_USERNAME, cfg.recipientUsername)
        putOrRemove(editor, K_PENDING_KEY, cfg.pendingOccurrenceKey)
        if (cfg.pendingOccurrenceMs != null) editor.putLong(K_PENDING_MS, cfg.pendingOccurrenceMs) else editor.remove(K_PENDING_MS)
        editor.commit()
    }

    private fun putOrRemove(editor: android.content.SharedPreferences.Editor, key: String, value: String?) {
        if (value.isNullOrBlank()) editor.remove(key) else editor.putString(key, value)
    }
}

object DailyAlarms {
    const val ACTION_SEND = "com.shenava.offlineasr.telegram.action.DAILY_SEND"
    const val EXTRA_TOKEN = "schedule_token"
    const val EXTRA_DUE_AT = "due_at_ms"
    const val EXTRA_KEY = "occurrence_key"
    private const val ALARM_PREFIX = "dastur://telegram-daily/"
    private const val REQUEST_CODE = 0xDA11

    sealed class ScheduleOutcome {
        data class Scheduled(val at: ZonedDateTime, val config: DailyConfig) : ScheduleOutcome()
        data object Disabled : ScheduleOutcome()
        data object NoExactPermission : ScheduleOutcome()
        data class Failed(val reason: String) : ScheduleOutcome()
    }

    sealed class ClaimOutcome {
        data class Claimed(val config: DailyConfig, val nextAt: ZonedDateTime?) : ClaimOutcome()
        data object Disabled : ClaimOutcome()
        data object Stale : ClaimOutcome()
        data object Duplicate : ClaimOutcome()
    }

    fun canScheduleExact(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    fun schedule(context: Context, after: ZonedDateTime = ZonedDateTime.now()): ScheduleOutcome =
        synchronized(DailyStore.LOCK) {
            val cfg = DailyStore.readLocked(context)
            if (!cfg.enabled) return ScheduleOutcome.Disabled
            scheduleNextLocked(context, cfg, after).first
        }

    /**
     * Atomically claims the due occurrence before any network activity and immediately arms the
     * next local-wall-time occurrence (unless exact alarms are not allowed). This prevents
     * duplicate sends after crashes/duplicate intents and keeps tomorrow's alarm alive even if
     * this attempt is interrupted.
     */
    fun claim(
        context: Context,
        token: String?,
        dueAtMs: Long,
        key: String?,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ClaimOutcome {
        return synchronized(DailyStore.LOCK) {
            val cfg = DailyStore.readLocked(context)
            when (val decision = DailySchedule.claim(cfg, token, dueAtMs, key, nowMs)) {
                DailySchedule.ClaimDecision.Disabled -> return@synchronized ClaimOutcome.Disabled
                DailySchedule.ClaimDecision.Stale -> return@synchronized ClaimOutcome.Stale
                DailySchedule.ClaimDecision.Duplicate -> return@synchronized ClaimOutcome.Duplicate
                is DailySchedule.ClaimDecision.Claim -> {
                    val attempted = cfg.copy(
                        lastClaimedKey = decision.key,
                        lastAttemptAtMs = nowMs,
                        lastOutcome = DailyOutcome.SENDING,
                        lastOutcomeDetail = "",
                        pendingOccurrenceMs = null,
                        pendingOccurrenceKey = null,
                    )
                    val (outcome, finalCfg) = scheduleNextLocked(context, attempted, DailySchedule.zonedAt(nowMs, zone))
                    ClaimOutcome.Claimed(finalCfg, (outcome as? ScheduleOutcome.Scheduled)?.at)
                }
            }
        }
    }

    /**
     * Replaces the enabled configuration (or disables it) atomically and arms the next occurrence.
     * A previous pending alarm for a different schedule token is cancelled so stale intents can
     * never fire after the user changes the schedule.
     */
    fun configure(
        context: Context,
        transform: (DailyConfig) -> DailyConfig,
        after: ZonedDateTime = ZonedDateTime.now(),
    ): ScheduleOutcome {
        return synchronized(DailyStore.LOCK) {
            val old = DailyStore.readLocked(context)
            val desired = transform(old).copy(pendingOccurrenceMs = null, pendingOccurrenceKey = null)
            if (!old.scheduleToken.isNullOrBlank() && old.scheduleToken != desired.scheduleToken) {
                cancelPending(context, old.scheduleToken)
            }
            DailyStore.writeLocked(context, desired)
            if (!desired.enabled) ScheduleOutcome.Disabled
            else scheduleNextLocked(context, desired, after).first
        }
    }

    fun isCurrentToken(context: Context, token: String?): Boolean = synchronized(DailyStore.LOCK) {
        if (token.isNullOrBlank()) return@synchronized false
        val cfg = DailyStore.readLocked(context)
        cfg.enabled && cfg.scheduleToken == token
    }

    @SuppressLint("ScheduleExactAlarm")
    private fun scheduleNextLocked(
        context: Context,
        cfg: DailyConfig,
        after: ZonedDateTime,
    ): Pair<ScheduleOutcome, DailyConfig> {
        if (!cfg.enabled) return ScheduleOutcome.Disabled to cfg
        val token = cfg.scheduleToken
        if (token.isNullOrBlank()) {
            return ScheduleOutcome.Failed("شناسهٔ زمان‌بندی موجود نیست.") to cfg
        }
        if (!canScheduleExact(context)) {
            val cleared = cfg.copy(pendingOccurrenceMs = null, pendingOccurrenceKey = null)
            DailyStore.writeLocked(context, cleared)
            return ScheduleOutcome.NoExactPermission to cleared
        }
        val next = DailySchedule.nextUnclaimedOccurrence(after, cfg.hour, cfg.minute, cfg.lastClaimedKey)
        val key = DailySchedule.occurrenceKey(next)
        val dueMs = next.toInstant().toEpochMilli()
        val updated = cfg.copy(pendingOccurrenceMs = dueMs, pendingOccurrenceKey = key)
        DailyStore.writeLocked(context, updated)
        return try {
            val pending = alarmPending(context, token, dueMs, key, update = true)
                ?: return failureLocked(context, updated, "ساخت درخواست آلارم ممکن نشد.")
            val manager = context.getSystemService(AlarmManager::class.java)
            manager.cancel(pending)
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, dueMs, pending)
            ScheduleOutcome.Scheduled(next, updated) to updated
        } catch (_: SecurityException) {
            val cleared = updated.copy(pendingOccurrenceMs = null, pendingOccurrenceKey = null)
            DailyStore.writeLocked(context, cleared)
            ScheduleOutcome.NoExactPermission to cleared
        } catch (e: Exception) {
            failureLocked(context, updated, e.message ?: "زمان‌بندی ممکن نشد.")
        }
    }

    private fun failureLocked(
        context: Context,
        cfg: DailyConfig,
        reason: String,
    ): Pair<ScheduleOutcome, DailyConfig> {
        val cleared = cfg.copy(pendingOccurrenceMs = null, pendingOccurrenceKey = null)
        DailyStore.writeLocked(context, cleared)
        return ScheduleOutcome.Failed(reason) to cleared
    }

    fun disable(context: Context): DailyConfig = synchronized(DailyStore.LOCK) {
        val cfg = DailyStore.readLocked(context)
        val token = cfg.scheduleToken
        val updated = cfg.copy(
            enabled = false,
            scheduleToken = null,
            pendingOccurrenceMs = null,
            pendingOccurrenceKey = null,
        )
        DailyStore.writeLocked(context, updated)
        if (!token.isNullOrBlank()) cancelPending(context, token)
        updated
    }

    fun reschedule(context: Context): ScheduleOutcome = synchronized(DailyStore.LOCK) {
        val cfg = DailyStore.readLocked(context)
        if (!cfg.enabled) return ScheduleOutcome.Disabled
        scheduleNextLocked(context, cfg, ZonedDateTime.now()).first
    }

    fun ensureScheduledIfMissing(context: Context) = synchronized(DailyStore.LOCK) {
        val cfg = DailyStore.readLocked(context)
        if (!cfg.enabled || cfg.pendingOccurrenceMs != null || !canScheduleExact(context)) return@synchronized
        scheduleNextLocked(context, cfg, ZonedDateTime.now())
    }

    fun recordOutcome(
        context: Context,
        token: String?,
        outcome: String,
        detail: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DailyConfig = synchronized(DailyStore.LOCK) {
        val cfg = DailyStore.readLocked(context)
        if (token.isNullOrBlank() || cfg.scheduleToken != token) return@synchronized cfg
        val updated = cfg.copy(
            lastOutcome = outcome,
            lastOutcomeDetail = detail,
            lastSuccessAtMs = if (outcome == DailyOutcome.SUCCESS) nowMs else cfg.lastSuccessAtMs,
        )
        DailyStore.writeLocked(context, updated)
        updated
    }

    private fun alarmPending(
        context: Context,
        token: String,
        dueAtMs: Long? = null,
        key: String? = null,
        update: Boolean,
    ): PendingIntent? {
        val intent = Intent(context, DailySender::class.java)
            .setAction(ACTION_SEND)
            .setData(Uri.parse("$ALARM_PREFIX$token"))
            .putExtra(EXTRA_TOKEN, token)
        if (dueAtMs != null) intent.putExtra(EXTRA_DUE_AT, dueAtMs)
        if (key != null) intent.putExtra(EXTRA_KEY, key)
        val flags = PendingIntent.FLAG_IMMUTABLE or
            (if (update) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE)
        return PendingIntent.getForegroundService(context, REQUEST_CODE, intent, flags)
    }

    private fun cancelPending(context: Context, token: String) {
        runCatching {
            val pending = alarmPending(context, token, update = false) ?: return@runCatching
            context.getSystemService(AlarmManager::class.java).cancel(pending)
        }
    }
}

/** SAF -> private per-file directory storage. Each copied file keeps its sanitized display name. */
object DailyFileStore {
    private const val DIR = "telegram_daily"

    private fun root(context: Context) = File(context.noBackupFilesDir, DIR)

    fun copyFromUri(context: Context, uri: Uri): CopiedFile {
        val app = context.applicationContext
        val resolver = app.contentResolver
        val rawName = queryDisplayName(resolver, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "file"
        val safeName = TelegramRules.sanitizeFileName(rawName)
        val workDir = File(root(app), UUID.randomUUID().toString())
        if (!workDir.mkdirs()) throw IOException("ساخت پوشهٔ داخلی فایل ممکن نشد.")
        val target = File(workDir, safeName)
        val temp = File(workDir, ".copy.tmp")
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException("فایل انتخاب‌شده باز نشد.")
            input.use { source ->
                FileOutputStream(temp).use { output ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(1 shl 20)
                    var total = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw IOException("کپی فایل لغو شد.")
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > TelegramRules.MAX_FILE_BYTES) {
                            throw IOException("حجم فایل بیشتر از محدودهٔ ۲ گیگابایتی تلگرام بدون پریمیوم است.")
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                    if (total <= 0L) throw IOException("فایل انتخاب‌شده خالی است.")
                    val sha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!temp.renameTo(target)) throw IOException("ذخیرهٔ فایل در حافظهٔ برنامه ممکن نشد.")
                    runCatching { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    return CopiedFile(target.absolutePath, safeName, total, sha)
                }
            }
        } catch (t: Throwable) {
            runCatching { workDir.deleteRecursively() }
            throw t
        }
    }

    fun deleteCopied(context: Context, path: String) {
        if (path.isBlank()) return
        runCatching {
            val base = root(context.applicationContext).canonicalFile
            val target = File(path).canonicalFile
            val prefix = base.path + File.separator
            if (!target.path.startsWith(prefix)) return
            if (target.isFile) target.delete()
            val parent = target.parentFile
            if (parent != null && parent.parentFile?.canonicalFile == base) {
                parent.listFiles()?.forEach { it.delete() }
                parent.delete()
            }
        }
    }

    private fun queryDisplayName(resolver: android.content.ContentResolver, uri: Uri): String? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index < 0) null else cursor.getString(index)
            }
        }.getOrNull()
}
