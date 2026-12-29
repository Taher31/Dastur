package com.shenava.offlineasr.assistant

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.icu.text.SimpleDateFormat
import android.icu.util.ULocale
import android.os.Build
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.shenava.offlineasr.R
import com.shenava.offlineasr.databinding.ActivityAssistantBinding
import kotlinx.coroutines.*
import java.time.*
import java.util.Date

fun LocalDateTime.display(): String =
    SimpleDateFormat("EEEE d MMMM y، HH:mm", ULocale("fa_IR@calendar=persian"))
        .format(Date.from(atZone(ZoneId.systemDefault()).toInstant()))

class OrganizerPanel(
    private val host: AppCompatActivity,
    private val ui: ActivityAssistantBinding,
    private val report: (String) -> Unit
) {
    private val store = Organizer.get(host)
    private var render: Job? = null
    var selected = ListKind.TASK
        private set
    private val permission = host.registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) report("ذخیره شد، اما اجازه نمایش یادآوری نداری.")
        else host.lifecycleScope.launch(Dispatchers.IO) { store.restore() }
    }

    init {
        ui.tasks.setOnClickListener { show(ListKind.TASK) }
        ui.shopping.setOnClickListener { show(ListKind.SHOPPING) }
        ui.waiting.setOnClickListener { show(ListKind.WAITING) }
        ui.add.setOnClickListener { newItem() }
        ui.plan.setOnClickListener { propose() }
    }

    private fun notifications() {
        if (Organizer.notificationsEnabled(host)) return
        if (Build.VERSION.SDK_INT >= 33 && host.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else report("ذخیره شد. برای یادآوری، اعلان‌های برنامه را فعال کن.")
    }

    fun add(plan: Plan.Add, phone: String? = null) {
        host.lifecycleScope.launch {
            val ids = withContext(Dispatchers.IO) { store.add(plan, phone) }
            show(plan.list)
            report(if (ids.isEmpty()) "از قبل ثبت شده است." else "در «${plan.list.title}» ثبت شد.")
            if (plan.due != null && ids.isNotEmpty()) notifications()
        }
    }

    /** «شیر رو سه تا کن» from the command line or voice. */
    fun adjustQuantity(item: String, quantity: String) {
        host.lifecycleScope.launch {
            val changed = withContext(Dispatchers.IO) { store.adjustQuantity(item, quantity) }
            if (changed == null) {
                report("«$item» در لیست خرید پیدا نشد.")
            } else {
                show(ListKind.SHOPPING)
                report("«${changed.first}» به «${changed.second}» تغییر کرد.")
            }
        }
    }

    /** «فقط شیر رو حذف کن» with an undo action. */
    fun removeItem(kind: ListKind, item: String) {
        host.lifecycleScope.launch {
            val removed = withContext(Dispatchers.IO) { store.removeMatching(kind, item) }
            if (removed == null) {
                report("«$item» در ${kind.title} پیدا نشد.")
                return@launch
            }
            show(kind)
            com.google.android.material.snackbar.Snackbar.make(ui.root, "«${removed.label}» حذف شد", 5000)
                .setAction("بازگردانی") {
                    add(Plan.Add(kind, listOf(removed.label), removed.due), removed.sender)
                }.show()
        }
    }

    fun show(kind: ListKind = selected) {
        selected = kind
        ui.heading.text = kind.title
        ui.plan.isVisible = kind == ListKind.TASK
        render?.cancel()
        ui.entries.removeAllViews()
        render = host.lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) { store.entries(kind) }
            if (rows.isEmpty()) row(host.getString(R.string.assist_empty))
            val listening = kind == ListKind.WAITING && Build.VERSION.SDK_INT >= 28 &&
                host.getSharedPreferences("access", 0).getBoolean("follow", false) &&
                host.packageName in NotificationManagerCompat.getEnabledListenerPackages(host)
            for (entry in rows) {
                val label = buildString {
                    append(if (kind == ListKind.SHOPPING) "☐  " else "•  ")
                    append(entry.label)
                    entry.due?.let { append("\n").append(it.display()) }
                    if (kind == ListKind.WAITING) append("\n").append(when {
                        entry.observed -> "پیام جدید دیده شد، پاسخ را بررسی کن"
                        listening && entry.sender != null -> "پاسخی در اعلان‌های قابل تطبیق دیده نشده"
                        else -> "وضعیت نامشخص • پیگیری دستی"
                    })
                }
                row(label).setOnClickListener { options(entry) }
            }
        }
    }

    private fun row(label: String) = TextView(host).apply {
        val pad = (14 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
        textSize = 17f
        text = label
        setTextColor(host.getColor(R.color.text_primary))
        ui.entries.addView(this)
    }

    private fun options(entry: Entry) {
        val done = when (entry.kind) {
            ListKind.SHOPPING -> "خریدم"
            ListKind.TASK -> "انجام شد"
            ListKind.WAITING -> "جواب گرفتم"
        }
        AlertDialog.Builder(host).setTitle(entry.label)
            .setItems(arrayOf(done, "تنظیم زمان یادآوری", "حذف")) { _, which ->
                if (which == 1) {
                    pickTime(entry.due ?: LocalDateTime.now().plusHours(1)) { change(mapOf(entry.id to it)) }
                } else host.lifecycleScope.launch {
                    withContext(Dispatchers.IO) { store.remove(entry.id) }
                    show()
                    com.google.android.material.snackbar.Snackbar.make(ui.root, "از فهرست حذف شد", 5000)
                        .setAction("بازگردانی") {
                            add(Plan.Add(entry.kind, listOf(entry.label), entry.due), entry.sender)
                        }.show()
                }
            }.show()
    }

    private fun newItem() {
        val kind = selected
        val input = EditText(host).apply {
            hint = when (kind) {
                ListKind.TASK -> "موضوع کار یا قرار"
                ListKind.SHOPPING -> "شیر، نان، تخم مرغ"
                ListKind.WAITING -> "نام کسی که برایش پیام فرستادی"
            }
        }
        val builder = AlertDialog.Builder(host).setTitle(kind.title).setView(input)
            .setNegativeButton("لغو", null)
            .setPositiveButton("ثبت") { _, _ ->
                val labels = input.text.toString().let { if (kind == ListKind.SHOPPING) it.split('،', ',') else listOf(it) }
                    .map { it.trim() }.filter { it.isNotBlank() }
                if (labels.isNotEmpty()) add(Plan.Add(kind, labels))
            }
        if (kind != ListKind.SHOPPING) builder.setNeutralButton("با یادآوری") { _, _ ->
            val title = input.text.toString().trim()
            if (title.isNotEmpty()) pickTime(LocalDateTime.now().plusHours(1)) { add(Plan.Add(kind, listOf(title), it)) }
        }
        builder.show()
    }

    private fun pickTime(start: LocalDateTime, result: (LocalDateTime) -> Unit) {
        DatePickerDialog(host, { _, y, m, d ->
            TimePickerDialog(host, { _, h, minute ->
                val time = LocalDateTime.of(y, m + 1, d, h, minute)
                if (time > LocalDateTime.now()) result(time) else report("زمانی در آینده انتخاب کن.")
            }, start.hour, start.minute, true).show()
        }, start.year, start.monthValue - 1, start.dayOfMonth).show()
    }

    private fun change(dates: Map<Long, LocalDateTime>) {
        host.lifecycleScope.launch {
            withContext(Dispatchers.IO) { store.changeDates(dates) }
            show()
            report("زمان‌ها ثبت شدند. یادآوری‌های عادی ممکن است با تأخیر برسند.")
            notifications()
        }
    }

    fun propose() {
        host.lifecycleScope.launch {
            val tasks = withContext(Dispatchers.IO) { store.entries(ListKind.TASK) }
            val open = tasks.filter { it.due == null }.associateBy { it.id }
            if (open.isEmpty()) return@launch report("کاری بدون زمان ثبت نشده است.")
            val dates = TaskPlanner.propose(LocalDateTime.now(), tasks.mapNotNull { it.due }, open.keys.toList())
            if (dates.isEmpty()) return@launch report("تا پایان جمعه بازه آزاد نداریم.")
            val text = dates.entries.joinToString("\n") { (id, due) -> "${open[id]?.label} • ${due.display()}" }
            val left = (open.keys - dates.keys).joinToString("، ") { open[it]!!.label }
            AlertDialog.Builder(host).setTitle("بازه‌های نیم‌ساعته از ۹ تا ۱۷")
                .setMessage("فقط برنامه داخل دستیار بررسی شده است.\n$text" +
                    if (left.isEmpty()) "" else "\nبدون زمان: $left")
                .setNegativeButton("لغو", null).setPositiveButton("اعمال") { _, _ -> change(dates) }.show()
        }
    }
}
