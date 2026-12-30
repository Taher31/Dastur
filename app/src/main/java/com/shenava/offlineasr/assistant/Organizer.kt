package com.shenava.offlineasr.assistant

import android.app.*
import android.content.*
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.time.*
import java.util.concurrent.Executors

data class Entry(
    val id: Long, val kind: ListKind, val label: String, val due: LocalDateTime?,
    val sender: String?, val observed: Boolean, val created: Long = 0L
)

/** Persist local wall time for travel and reboot. Never persist draft bodies or notifications. */
class Organizer private constructor(private val context: Context) :
    SQLiteOpenHelper(context, "organizer.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE entries(
            id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, label TEXT NOT NULL,
            due TEXT, sender TEXT, created INTEGER NOT NULL, observed INTEGER NOT NULL DEFAULT 0,
            notified INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("CREATE INDEX bySender ON entries(sender, observed)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Missing migration from $oldVersion to $newVersion")

    fun entries(kind: ListKind? = null): List<Entry> {
        val filter = if (kind == null) "" else " WHERE kind=?"
        val order = if (kind == ListKind.JOURNAL) " ORDER BY created DESC, id DESC" else " ORDER BY due IS NULL,due,id"
        return readableDatabase.rawQuery(
            "SELECT id,kind,label,due,sender,observed,created FROM entries$filter$order",
            kind?.let { arrayOf(it.name) }
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Entry(
                    cursor.getLong(0), ListKind.valueOf(cursor.getString(1)), cursor.getString(2),
                    cursor.getString(3)?.let { LocalDateTime.parse(it) }, cursor.getString(4),
                    cursor.getInt(5) == 1, cursor.getLong(6)
                ))
            }
        }
    }

    /** Row counts per list for the home-screen stat pills. */
    fun counts(): Map<ListKind, Int> {
        val result = HashMap<ListKind, Int>()
        readableDatabase.rawQuery("SELECT kind, COUNT(*) FROM entries GROUP BY kind", null).use { c ->
            while (c.moveToNext()) {
                val kind = runCatching { ListKind.valueOf(c.getString(0)) }.getOrNull() ?: continue
                result[kind] = c.getInt(1)
            }
        }
        return result
    }

    @Synchronized fun add(plan: Plan.Add, sender: String? = null): List<Long> {
        val db = writableDatabase
        val ids = mutableListOf<Long>()
        db.beginTransaction()
        try {
            // Journal notes always append (the same sentence may be logged on another day).
            val existing = if (plan.list == ListKind.JOURNAL) mutableSetOf()
            else entries(plan.list).map { normalize(it.label) to it.due }.toMutableSet()
            for (label in plan.items) {
                if (sender == null && !existing.add(normalize(label) to plan.due)) continue
                ids += db.insertOrThrow("entries", null, ContentValues().apply {
                    put("kind", plan.list.name)
                    put("label", label)
                    put("due", plan.due?.toString())
                    put("sender", sender)
                    put("created", System.currentTimeMillis())
                })
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        plan.due?.let { due -> ids.forEach { schedule(it, due) } }
        return ids
    }

    @Synchronized fun changeDates(dates: Map<Long, LocalDateTime>) {
        dates.forEach { (id, due) ->
            val count = writableDatabase.update("entries", ContentValues().apply {
                put("due", due.toString())
                put("notified", 0)
            }, "id=?", arrayOf(id.toString()))
            if (count > 0) schedule(id, due)
        }
    }

    @Synchronized fun remove(id: Long) {
        writableDatabase.delete("entries", "id=?", arrayOf(id.toString()))
        alarms.cancel(intent(id))
        context.getSystemService(NotificationManager::class.java).cancel("entry", id.toInt())
    }

    /**
     * «شیر رو سه تا کن»: rewrites the matching shopping row, keeping the row id so the list
     * order and any reminder stay untouched. Returns the old and new label, or null.
     */
    @Synchronized fun adjustQuantity(item: String, quantity: String): Pair<String, String>? {
        val wanted = normalize(item)
        val row = entries(ListKind.SHOPPING).firstOrNull {
            normalize(it.label) == wanted || normalize(itemNoun(it.label)) == wanted
        } ?: return null
        val noun = itemNoun(row.label)
        val newLabel = "$quantity $noun".trim()
        if (normalize(newLabel) != normalize(row.label)) {
            writableDatabase.update("entries", ContentValues().apply { put("label", newLabel) },
                "id=?", arrayOf(row.id.toString()))
        }
        return row.label to newLabel
    }

    /** Removes the first row matching [item] and returns it so the UI can offer undo. */
    @Synchronized fun removeMatching(kind: ListKind, item: String): Entry? {
        val wanted = normalize(item)
        val row = entries(kind).firstOrNull {
            normalize(it.label) == wanted || normalize(itemNoun(it.label)) == wanted
        } ?: return null
        remove(row.id)
        return row
    }

    fun observe(sender: String, time: Long) {
        writableDatabase.execSQL(
            "UPDATE entries SET observed=1 WHERE sender=? AND created < ? AND observed=0",
            arrayOf(sender, time)
        )
    }

    private val alarms get() = context.getSystemService(AlarmManager::class.java)
    private fun intent(id: Long) = PendingIntent.getBroadcast(context, 0,
        Intent(context, ReminderReceiver::class.java).setAction("dastur.REMINDER").setData(Uri.parse("dastur://entry/$id")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    // These are flexible reminders, never a replacement for a wake-up alarm.
    private fun schedule(id: Long, due: LocalDateTime) {
        val millis = due.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, intent(id))
    }

    @Synchronized fun restore(trigger: Long? = null) {
        val now = LocalDateTime.now()
        readableDatabase.rawQuery("SELECT id,due,kind FROM entries WHERE due IS NOT NULL AND notified=0", null)
            .use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    if (trigger != null && id != trigger) continue
                    val due = LocalDateTime.parse(c.getString(1))
                    if (due > now) schedule(id, due)
                    else if (notify(id, ListKind.valueOf(c.getString(2)))) {
                        writableDatabase.execSQL("UPDATE entries SET notified=1 WHERE id=?", arrayOf(id))
                    }
                }
            }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun notify(id: Long, kind: ListKind): Boolean {
        if (!notificationsEnabled(context)) return false
        val open = PendingIntent.getActivity(context, id.toInt(),
            Intent(context, AssistantActivity::class.java).putExtra("list", kind.name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val note = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(com.shenava.offlineasr.R.drawable.ic_mic)
            .setContentTitle(kind.title).setContentText("وقت پیگیری است. برای دیدن جزئیات لمس کن.")
            .setContentIntent(open).setAutoCancel(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        return try {
            context.getSystemService(NotificationManager::class.java).notify("entry", id.toInt(), note)
            true
        } catch (_: SecurityException) { false }
    }

    companion object {
        private const val CHANNEL = "reminders"
        @Volatile private var instance: Organizer? = null
        fun get(context: Context): Organizer = instance ?: synchronized(this) {
            instance ?: Organizer(context.applicationContext).also { instance = it }
        }
        fun notificationsEnabled(ctx: Context): Boolean {
            val manager = ctx.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "یادآوری‌ها", NotificationManager.IMPORTANCE_DEFAULT))
            return NotificationManagerCompat.from(ctx).areNotificationsEnabled() &&
                manager.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf("dastur.REMINDER", Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) return
        val pending = goAsync()
        worker.execute {
            try { Organizer.get(context).restore(intent.data?.lastPathSegment?.toLongOrNull()) }
            finally { pending.finish() }
        }
    }
    private companion object { val worker = Executors.newSingleThreadExecutor() }
}
