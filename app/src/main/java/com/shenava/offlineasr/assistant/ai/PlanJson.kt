package com.shenava.offlineasr.assistant.ai

import com.shenava.offlineasr.assistant.AskKind
import com.shenava.offlineasr.assistant.ListKind
import com.shenava.offlineasr.assistant.Plan
import com.shenava.offlineasr.assistant.latinDigits
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

/**
 * Turns the local model's single JSON object into a validated [Plan].
 *
 * The model only proposes values. Time, day rollover and bounds are computed here with
 * deterministic device logic, and anything unexpected becomes null so the caller can ask
 * or fall back to the rule engine instead of running a doubtful action.
 */
object PlanJson {
    const val MAX_INPUT = 400
    private val mobile = Regex("""(?:09\d{9}|\+989\d{9})""")
    private const val noneHour = -1 // sentinel emitted when the hour was not said

    private val numberWords = setOf(
        "صفر", "یک", "یه", "دو", "سه", "چهار", "چار", "پنج", "شش", "شیش", "هفت", "هشت", "نه",
        "ده", "یازده", "دوازده", "سیزده", "چهارده", "پانزده", "شانزده", "هفده", "هجده", "نوزده",
        "بیست", "سی", "چهل", "پنجاه", "شصت", "نیم", "ربع",
    )
    private val timeWords = numberWords + setOf("ساعت", "دقیقه", "ثانیه", "صبح", "بامداد", "ظهر", "عصر", "شب", "امروز", "فردا", "پسفردا")
    private val digits = Regex("[0-9]")
    private val alarmIntent = listOf("بیدار", "زنگ", "آلارم", "الارم", "یادم", "یادآور", "یادا", "خبرم", "صدام", "هشدار")
    private val shoppingIntent = listOf("بخر", "خرید", "اضافه", "بگیر")

    /**
     * The model may only propose fields that have evidence in the user's sentence.
     * Deterministic check: a time, a duration, a phone number, the message body or the items
     * must actually occur in the request; otherwise the proposal is discarded (returns null).
     */
    private fun hasEvidence(plan: Plan, rawRequest: String): Boolean {
        val request = rawRequest.lowercase().replace('ي', 'ی').replace('ك', 'ک').replace('\u200c', ' ')
        val words = request.split(Regex("[\\s،,؛;؟?!.:()«»\"'-]+")).filter { it.isNotEmpty() }
        val hasTime = words.any { it in timeWords || digits.containsMatchIn(it) || it.contains(':') }
        return when (plan) {
            is Plan.Alarm -> hasTime && alarmIntent.any { it in request }
            is Plan.Timer -> hasTime && (alarmIntent + "تایمر").any { it in request }
            is Plan.Music -> plan.query.isNotBlank() && plan.query.split(' ').any { it.length >= 2 && request.contains(it) }
            is Plan.Draft -> {
                val body = plan.body.lowercase().replace('ي', 'ی').replace('ك', 'ک')
                body.isNotBlank() && request.replace(Regex("\\s+"), " ").contains(body.replace(Regex("\\s+"), " "))
            }
            is Plan.Contact -> plan.number.length >= 8 &&
                latinDigits(request).filter { it.isDigit() }.contains(plan.number.filter { it.isDigit() }.takeLast(10))
            is Plan.Add -> plan.items.isNotEmpty() && plan.items.all { item ->
                val parts = item.lowercase().split(' ').filter { it.isNotEmpty() }
                item.lowercase() in request || parts.all { part -> part in request }
            } && (plan.list != ListKind.SHOPPING || shoppingIntent.any { it in request })
            is Plan.Weekly -> words.any { it in timeWords || digits.containsMatchIn(it) }
            is Plan.Quantity, is Plan.Remove -> plan.toString().let { true }
            is Plan.Show -> when (plan.list) {
                ListKind.SHOPPING -> listOf("بخر", "خرید", "لیست").any { it in request }
                ListKind.TASK -> listOf("برنامه", "کار", "کارها", "امروز").any { it in request }
                ListKind.WAITING -> listOf("پیام", "پاسخ", "جواب", "منتظر").any { it in request }
                ListKind.JOURNAL -> listOf("روزنگار", "امروز", "کردم", "خلاصه", "گزارش").any { it in request }
            }
            is Plan.OnArrival, is Plan.Ask, is Plan.Control -> true
        }
    }

    /**
     * Parses [raw] into a Plan. Returns null when the output is not valid, contradictory or
     * outside what the fixed schema and this function allow. When [request] is given, proposals
     * without evidence in the user's words are rejected too.
     */
    fun decode(raw: String, now: LocalDateTime, request: String? = null): Plan? = decodeInternal(raw, now, request)

    private fun decodeInternal(raw: String, now: LocalDateTime, request: String?): Plan? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_INPUT + 1500) return null
        if (!singleObject(text)) return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null

        val kind = json.optString("kind")
        val hours = json.optInt("hour", noneHour)
        val minute = json.optInt("minute", 0)
        val seconds = json.optInt("seconds", 0)
        val list = when (json.optString("list")) {
            "shopping" -> ListKind.SHOPPING
            "task" -> ListKind.TASK
            "waiting" -> ListKind.WAITING
            else -> null
        }
        val day = json.optString("day")
        val due = json.optString("due")
        if (hours != noneHour && (hours !in 0..23 || minute !in 0..59)) {
            return ask(json, "این ساعت نامعتبر است. ساعت و دقیقه را دوباره بگو.")
        }
        val time = if (hours == noneHour) null else LocalTime.of(hours, minute)

        val result = when (kind) {
            "alarm" -> {
                if (time == null) return ask(json, "چه ساعتی یادآوری بگذارم؟")
                alarm(time, day, now) ?: ask(json, "این زمان گذشته یا نامعتبر است. روز و ساعت را دوباره بگو.")
            }
            "timer" -> if (seconds in 1..86400) Plan.Timer(seconds) else ask(json, "تایمر چند دقیقه یا چند ثانیه باشد؟")
            "music" -> {
                val query = clean(json.optString("query"))
                if (query.isEmpty()) ask(json, "چه آهنگی پخش کنم؟") else Plan.Music(query)
            }
            "control" -> when (json.optString("control")) {
                "pause" -> Plan.Control.PAUSE
                "resume" -> Plan.Control.RESUME
                "next" -> Plan.Control.NEXT
                "cancel" -> Plan.Control.CANCEL
                else -> null
            }
            "add" -> {
                val kindList = list ?: return null
                val items = items(json)
                if (items.isEmpty()) return ask(json, "چه چیزی اضافه کنم؟")
                val whenDue = if (kindList == ListKind.TASK) deadline(due, now) else null
                Plan.Add(kindList, items, whenDue)
            }
            "show" -> if (list != null) Plan.Show(list) else null
            "contact" -> {
                val name = clean(json.optString("name"))
                val number = latinDigits(json.optString("number")).replace(" ", "").replace("-", "")
                if (name.isEmpty()) return ask(json, "این شماره به اسم کی ذخیره شود؟")
                if (!mobile.matches(number)) return ask(json, "شماره موبایل را با ۰۹ یا ‎+۹۸ وارد کن.", prefix = "شماره ${json.optString("number")} رو به اسم $name")
                Plan.Contact(name, number)
            }
            "draft" -> {
                val name = clean(json.optString("name"))
                val body = clean(json.optString("body"))
                if (name.isEmpty() || body.isEmpty()) return ask(json, "به کی و چه پیامی بفرستم؟")
                val whatsapp = when (json.optString("channel")) {
                    "whatsapp" -> true
                    "sms" -> false
                    else -> return ask(json, "پیام را با واتساپ بفرستم یا پیامک؟")
                }
                Plan.Draft(name, body, whatsapp)
            }
            "clarify" -> {
                val question = clean(json.optString("question")).takeIf { it.isNotEmpty() }
                    ?: "بیشتر توضیح می‌دهی؟"
                Plan.Ask(question, kind = AskKind.CLARIFY)
            }
            else -> null
        }
        if (result != null && request != null && !hasEvidence(result, request)) return null
        return result
    }

    private fun ask(json: JSONObject, fallback: String, prefix: String = ""): Plan {
        val question = clean(json.optString("question")).takeIf { it.isNotEmpty() } ?: fallback
        return Plan.Ask(question, prefix, AskKind.CLARIFY)
    }

    private fun clean(value: String?) = value?.replace('\n', ' ')?.trim().orEmpty()

    /** True when [text] is exactly one JSON object with nothing before or after it. */
    private fun singleObject(text: String): Boolean {
        if (!text.startsWith("{") || !text.endsWith("}")) return false
        var depth = 0
        var inString = false
        var escaped = false
        for (i in text.indices) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth < 0) return false
                    if (depth == 0 && i != text.length - 1) return false
                }
            }
        }
        return depth == 0 && !inString
    }

    private fun items(json: JSONObject): List<String> {
        val array = json.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until minOf(array.length(), 10)) {
            val item = clean(array.optString(i))
            if (item.isNotEmpty() && item.length <= 80 && out.none { it == item }) out.add(item)
        }
        return out
    }

    private val weekdays = mapOf(
        "saturday" to DayOfWeek.SATURDAY, "sunday" to DayOfWeek.SUNDAY, "monday" to DayOfWeek.MONDAY,
        "tuesday" to DayOfWeek.TUESDAY, "wednesday" to DayOfWeek.WEDNESDAY, "thursday" to DayOfWeek.THURSDAY,
        "friday" to DayOfWeek.FRIDAY,
    )

    /** Converts the model's day name and wall clock into the next valid future occurrence. */
    private fun alarm(time: LocalTime, day: String, now: LocalDateTime): Plan? {
        val today = now.toLocalDate()
        val date = when (day) {
            "tomorrow" -> today.plusDays(1)
            "after_tomorrow" -> today.plusDays(2)
            "today", "none", "" -> {
                val at = today.atTime(time)
                return if (at > now) Plan.Alarm(at) else Plan.Alarm(today.plusDays(1).atTime(time))
            }
            else -> weekdays[day]?.let { today.with(TemporalAdjusters.nextOrSame(it)) } ?: return null
        }
        val at = date.atTime(time)
        // A named weekday that is today with a passed hour means next week's occurrence.
        if (day in weekdays && date == today) {
            return Plan.Alarm(if (at > now) at else date.plusWeeks(1).atTime(time))
        }
        // "today" was handled above, so an equal/past time here is contradictory.
        if (at <= now) return null
        return Plan.Alarm(at)
    }

    /** Deadlines are local days with a deterministic default reminder hour. */
    private fun deadline(due: String, now: LocalDateTime): LocalDateTime? {
        val today = now.toLocalDate()
        if (due == "next_week") {
            // «هفته آینده»: the Saturday that starts next week (Iranian week), morning reminder.
            // From Saturday itself that is seven days later; on other days it is the coming Saturday.
            val comingSaturday = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
            val start = if (comingSaturday == today) comingSaturday.plusWeeks(1) else comingSaturday
            return start.atTime(9, 0)
        }
        val date = when (due) {
            "today" -> today
            "tomorrow" -> today.plusDays(1)
            "friday", "weekend" -> today.with(TemporalAdjusters.nextOrSame(DayOfWeek.FRIDAY))
            else -> return null
        }
        val at = date.atTime(20, 0)
        return if (at > now) at else if (due == "friday" || due == "weekend") date.plusWeeks(1).atTime(20, 0) else today.plusDays(1).atTime(9, 0)
    }
}
