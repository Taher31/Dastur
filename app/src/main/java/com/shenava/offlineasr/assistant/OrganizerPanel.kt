package com.shenava.offlineasr.assistant

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.icu.text.SimpleDateFormat
import android.icu.util.ULocale
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.shenava.offlineasr.R
import com.shenava.offlineasr.assistant.ai.LlmHost
import com.shenava.offlineasr.databinding.ActivityAssistantBinding
import kotlinx.coroutines.*
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date

fun LocalDateTime.display(): String =
    SimpleDateFormat("EEEE d MMMM y، HH:mm", ULocale("fa_IR@calendar=persian"))
        .format(Date.from(atZone(ZoneId.systemDefault()).toInstant()))

fun LocalDate.displayDate(): String =
    SimpleDateFormat("EEEE d MMMM y", ULocale("fa_IR@calendar=persian"))
        .format(Date.from(atStartOfDay(ZoneId.systemDefault()).toInstant()))

internal fun persianDigits(value: Int): String = buildString {
    for (c in value.toString()) append(if (c in '0'..'9') '۰' + (c - '0') else c)
}

private fun Long.clockLabel(): String =
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(Date(this))

/**
 * Drives the four home lists (برنامه، خرید، منتظر پاسخ، روزنگار): rendering, adding,
 * editing and the daily-journal tidy summary with optional local-AI summary.
 */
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
        if (!ok) report("ذخیره شد، اما اجازهٔ نمایش یادآوری نداری.")
        else host.lifecycleScope.launch(Dispatchers.IO) { store.restore() }
    }

    init {
        ui.tasks.setOnClickListener { show(ListKind.TASK) }
        ui.shopping.setOnClickListener { show(ListKind.SHOPPING) }
        ui.waiting.setOnClickListener { show(ListKind.WAITING) }
        ui.journal.setOnClickListener { show(ListKind.JOURNAL) }
        ui.add.setOnClickListener { newItem() }
        ui.plan.setOnClickListener { if (selected == ListKind.JOURNAL) summary() else propose() }
        ui.statTasks.setOnClickListener { show(ListKind.TASK) }
        ui.statShopping.setOnClickListener { show(ListKind.SHOPPING) }
        ui.statWaiting.setOnClickListener { show(ListKind.WAITING) }
        ui.statJournal.setOnClickListener { show(ListKind.JOURNAL) }
    }

    private fun dp(value: Int) = (value * host.resources.displayMetrics.density).toInt()

    private fun tone(id: Int) = ContextCompat.getColor(host, id)

    private fun notifications() {
        if (Organizer.notificationsEnabled(host)) return
        if (Build.VERSION.SDK_INT >= 33 && host.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else report("ذخیره شد. برای یادآوری، اعلان‌های برنامه را فعال کن.")
    }

    fun add(plan: Plan.Add, phone: String? = null) {
        host.lifecycleScope.launch {
            val ids = withContext(Dispatchers.IO) { store.add(plan, phone) }
            show(plan.list)
            report(
                when {
                    plan.list == ListKind.JOURNAL -> host.getString(R.string.assist_journal_saved)
                    ids.isEmpty() -> "از قبل ثبت شده است."
                    else -> "در «${plan.list.title}» ثبت شد."
                }
            )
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
            undoBar("«${removed.label}» حذف شد") {
                add(Plan.Add(kind, listOf(removed.label), removed.due), removed.sender)
            }
        }
    }

    private fun undoBar(message: String, undo: () -> Unit) {
        com.google.android.material.snackbar.Snackbar.make(ui.root, message, 5000)
            .setAction("بازگردانی") { undo() }
            .setBackgroundTint(tone(R.color.navy))
            .setTextColor(tone(R.color.hero_text))
            .setActionTextColor(tone(R.color.gold))
            .show()
    }

    fun show(kind: ListKind = selected) {
        selected = kind
        ui.heading.text = kind.title
        markSelected(kind)
        ui.plan.isVisible = kind == ListKind.TASK || kind == ListKind.JOURNAL
        ui.plan.text = host.getString(if (kind == ListKind.JOURNAL) R.string.assist_summary else R.string.assist_plan)
        ui.add.text = if (kind == ListKind.JOURNAL) "ثبت یادداشت" else host.getString(R.string.assist_add)
        render?.cancel()
        ui.entries.removeAllViews()
        render = host.lifecycleScope.launch {
            val (all, counts) = withContext(Dispatchers.IO) {
                store.entries() to store.counts()
            }
            if (!isActive) return@launch
            ui.countTasks.text = persianDigits(counts[ListKind.TASK] ?: 0)
            ui.countShopping.text = persianDigits(counts[ListKind.SHOPPING] ?: 0)
            ui.countWaiting.text = persianDigits(counts[ListKind.WAITING] ?: 0)
            ui.countJournal.text = persianDigits(counts[ListKind.JOURNAL] ?: 0)

            val rows = all.filter { it.kind == kind }
            if (rows.isEmpty()) emptyRow(kind)
            val listening = kind == ListKind.WAITING && Build.VERSION.SDK_INT >= 28 &&
                host.getSharedPreferences("access", 0).getBoolean("follow", false) &&
                host.packageName in NotificationManagerCompat.getEnabledListenerPackages(host)
            for (entry in rows) ui.entries.addView(styledRow(entry, listening))
        }
    }

    private fun markSelected(kind: ListKind) {
        ui.tasks.isSelected = kind == ListKind.TASK
        ui.shopping.isSelected = kind == ListKind.SHOPPING
        ui.waiting.isSelected = kind == ListKind.WAITING
        ui.journal.isSelected = kind == ListKind.JOURNAL
        ui.headingIcon.setImageResource(
            when (kind) {
                ListKind.TASK -> R.drawable.ic_history
                ListKind.SHOPPING -> R.drawable.ic_bag
                ListKind.WAITING -> R.drawable.ic_hourglass
                ListKind.JOURNAL -> R.drawable.ic_book
            }
        )
    }

    private fun iconFor(kind: ListKind) = when (kind) {
        ListKind.TASK -> R.drawable.ic_check
        ListKind.SHOPPING -> R.drawable.ic_bag
        ListKind.WAITING -> R.drawable.ic_hourglass
        ListKind.JOURNAL -> R.drawable.ic_book
    }

    private fun emptyRow(kind: ListKind) {
        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(26), dp(18), dp(26))
        }
        val badge = ImageView(host).apply {
            setImageResource(iconFor(kind))
            setColorFilter(tone(R.color.gold_dark))
            setBackgroundResource(R.drawable.bg_icon_badge)
            setPadding(dp(13), dp(13), dp(13), dp(13))
        }
        box.addView(badge, LinearLayout.LayoutParams(dp(54), dp(54)))
        val hint = TextView(host).apply {
            text = host.getString(
                when (kind) {
                    ListKind.TASK -> R.string.assist_empty_tasks
                    ListKind.SHOPPING -> R.string.assist_empty_shopping
                    ListKind.WAITING -> R.string.assist_empty_waiting
                    ListKind.JOURNAL -> R.string.assist_empty_journal
                }
            )
            gravity = Gravity.CENTER
            textSize = 13.5f
            setTextColor(tone(R.color.text_secondary))
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(10), dp(12), dp(10), 0)
        }
        box.addView(hint)
        ui.entries.addView(box)
    }

    private fun styledRow(entry: Entry, listening: Boolean): View {
        val line = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = ContextCompat.getDrawable(host, R.drawable.bg_stat)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val badge = ImageView(host).apply {
            setImageResource(iconFor(entry.kind))
            setColorFilter(tone(R.color.navy))
            setBackgroundResource(R.drawable.bg_icon_badge)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        line.addView(badge, LinearLayout.LayoutParams(dp(38), dp(38)))

        val column = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(6)
            }
        }
        val title = TextView(host).apply {
            text = entry.label
            textSize = 15.5f
            setTextColor(tone(R.color.text_primary))
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 4
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        column.addView(title)

        val secondary: String? = when (entry.kind) {
            ListKind.SHOPPING -> entry.due?.display()?.let { "یادآوری: $it" }
            ListKind.TASK -> entry.due?.display()
            ListKind.WAITING -> when {
                entry.observed -> "پیام جدید دیده شد، پاسخ را بررسی کن"
                listening && entry.sender != null -> "پاسخی در اعلان‌های قابل تطبیق دیده نشده"
                entry.due != null -> "پیگیری: ${entry.due.display()}"
                else -> "وضعیت نامشخص • پیگیری دستی"
            }
            ListKind.JOURNAL -> if (entry.created > 0) "ساعت ${entry.created.clockLabel()}" else null
        }
        if (!secondary.isNullOrBlank()) {
            column.addView(TextView(host).apply {
                text = secondary
                textSize = 12.5f
                setTextColor(
                    if (entry.kind == ListKind.WAITING && entry.observed) tone(R.color.success)
                    else tone(R.color.text_secondary)
                )
                setPadding(0, dp(3), 0, 0)
            })
        }
        line.addView(column)

        val chevron = ImageView(host).apply {
            setImageResource(R.drawable.ic_chevron)
            setColorFilter(tone(R.color.divider))
        }
        line.addView(chevron, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(2) })

        line.setOnClickListener { options(entry) }
        return line
    }

    private fun options(entry: Entry) {
        if (entry.kind == ListKind.JOURNAL) {
            AlertDialog.Builder(host).setTitle("یادداشت امروز")
                .setItems(arrayOf(host.getString(R.string.assist_journal_remove))) { _, _ ->
                    host.lifecycleScope.launch {
                        withContext(Dispatchers.IO) { store.remove(entry.id) }
                        show()
                        undoBar(host.getString(R.string.assist_journal_removed)) {
                            add(Plan.Add(ListKind.JOURNAL, listOf(entry.label), null), null)
                        }
                    }
                }
                .setNegativeButton("بستن", null).show()
            return
        }
        val done = when (entry.kind) {
            ListKind.SHOPPING -> "خریدم"
            ListKind.TASK -> "انجام شد"
            else -> "جواب گرفتم"
        }
        val labels = arrayOf(done, "تنظیم زمان یادآوری", "حذف")
        AlertDialog.Builder(host).setTitle(entry.label)
            .setItems(labels) { _, which ->
                if (which == 1) {
                    pickTime(entry.due ?: LocalDateTime.now().plusHours(1)) { change(mapOf(entry.id to it)) }
                } else host.lifecycleScope.launch {
                    withContext(Dispatchers.IO) { store.remove(entry.id) }
                    show()
                    undoBar("از فهرست حذف شد") {
                        add(Plan.Add(entry.kind, listOf(entry.label), entry.due), entry.sender)
                    }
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
                ListKind.JOURNAL -> host.getString(R.string.assist_journal_hint)
            }
            if (kind == ListKind.JOURNAL) {
                minLines = 2
                maxLines = 5
                gravity = Gravity.TOP or Gravity.START
                setInputType(android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE)
            }
            val pad = dp(20)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val splitter = Regex("[.؛\\n]+")
        val builder = AlertDialog.Builder(host).setTitle(kind.title).setView(input)
            .setNegativeButton("لغو", null)
            .setPositiveButton(if (kind == ListKind.JOURNAL) "ثبت یادداشت" else "ثبت") { _, _ ->
                val raw = input.text.toString().trim()
                val labels = when (kind) {
                    ListKind.SHOPPING -> raw.split('،', ',')
                    ListKind.JOURNAL -> raw.split(splitter)
                    else -> listOf(raw)
                }.map { it.trim() }.filter { it.isNotBlank() }.take(8)
                if (labels.isNotEmpty()) add(Plan.Add(kind, labels))
            }
        if (kind != ListKind.SHOPPING && kind != ListKind.JOURNAL) builder.setNeutralButton("با یادآوری") { _, _ ->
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

    // ---------------------------------------------------------------------------------------------
    // «روزنگار امروز»: tidy daily report + optional local-Qwen summary
    // ---------------------------------------------------------------------------------------------

    private fun summary() {
        host.lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) { store.entries(ListKind.JOURNAL) }
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now()
            val todayRows = rows
                .filter { it.created > 0 && Instant.ofEpochMilli(it.created).atZone(zone).toLocalDate() == today }
                .sortedBy { it.created }
            if (todayRows.isEmpty()) {
                report(host.getString(R.string.assist_summary_empty))
                return@launch
            }
            val dateLabel = today.displayDate()
            val tidy = buildString {
                append(dateLabel).append('\n')
                for (entry in todayRows) {
                    append("• ").append(entry.created.clockLabel()).append("  ").append(entry.label).append('\n')
                }
                append("جمع: ").append(persianDigits(todayRows.size)).append(" یادداشت")
            }
            val dialog = AlertDialog.Builder(host)
                .setTitle(R.string.assist_summary_title)
                .setMessage(tidy)
                .setPositiveButton(R.string.assist_summary_ai, null)
                .setNeutralButton(R.string.assist_summary_copy) { _, _ -> copy(tidy) }
                .setNegativeButton("بستن", null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    runSummary(todayRows, dateLabel, tidy)
                }
            }
            dialog.show()
        }
    }

    private fun runSummary(rows: List<Entry>, dateLabel: String, tidy: String) {
        val progress = AlertDialog.Builder(host)
            .setTitle(R.string.assist_summary_title)
            .setMessage(host.getString(R.string.assist_summary_ai_busy))
            .setCancelable(false)
            .setNegativeButton("لغو") { _, _ -> LlmHost.cancel() }
            .create()
        progress.show()
        val notes = rows.map { entry -> "${entry.created.clockLabel()} ${entry.label}" }
        LlmHost.summarize(
            notes = notes,
            dateLabel = dateLabel,
            onPhase = { phase -> if (progress.isShowing) progress.setMessage(phase) },
            onDone = { outcome ->
                if (progress.isShowing) progress.dismiss()
                if (host.isFinishing || host.isDestroyed) return@summarize
                val text = outcome.text
                if (text.isNullOrBlank()) {
                    AlertDialog.Builder(host).setTitle(R.string.assist_summary_title)
                        .setMessage("${outcome.error ?: host.getString(R.string.assist_summary_ai_failed)}\n\n$tidy")
                        .setPositiveButton("بستن", null)
                        .setNeutralButton(R.string.assist_summary_copy) { _, _ -> copy(tidy) }
                        .show()
                } else {
                    val footer = "\n\n— ${host.getString(R.string.assist_summary_ai_note)} • ${persianDigits((outcome.millis / 1000).toInt())} ثانیه"
                    val body = "$text$footer\n\n──────────\n$tidy"
                    AlertDialog.Builder(host).setTitle(R.string.assist_summary_title)
                        .setMessage(body)
                        .setPositiveButton("بستن", null)
                        .setNeutralButton(R.string.assist_summary_copy) { _, _ -> copy(text) }
                        .show()
                }
            }
        )
    }

    private fun copy(text: String) {
        val cm = host.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(host.getString(R.string.app_name), text))
        report("کپی شد.")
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
