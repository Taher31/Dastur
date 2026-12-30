package com.shenava.offlineasr.assistant

import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDateTime

/** Why a request needs another turn: missing data in a known command, or nothing recognized. */
enum class AskKind { CLARIFY, UNKNOWN }

/** A plan describes a request. Parsing, including a future local model, never performs I/O. */
sealed interface Plan {
    data class Ask(val question: String, val prefix: String = "", val kind: AskKind = AskKind.CLARIFY) : Plan
    data class Alarm(val at: LocalDateTime) : Plan
    data class Timer(val seconds: Int) : Plan
    data class Music(val query: String) : Plan
    enum class Control : Plan { PAUSE, RESUME, NEXT, CANCEL }
    data class Add(val list: ListKind, val items: List<String>, val due: LocalDateTime? = null) : Plan
    data class Show(val list: ListKind) : Plan
    data class Contact(val name: String, val number: String) : Plan
    data class Draft(val name: String, val body: String, val whatsapp: Boolean) : Plan

    /** «شیر رو سه تا کن»: change the quantity of an existing shopping row. */
    data class Quantity(val item: String, val quantity: String) : Plan

    /** «فقط شیر رو حذف کن»: remove one row from a list. */
    data class Remove(val list: ListKind, val item: String) : Plan

    /** «وقتی رسیدم سوپرمارکت لیستمو نشون بده»: optional arrival reminder for the shopping list. */
    data class OnArrival(val place: String) : Plan

    /** «هر شنبه ساعت هفت صبح بیدارم کن»: repeating weekly alarm on the internal alarm clock. */
    data class Weekly(val hour: Int, val minute: Int, val days: List<DayOfWeek>) : Plan
}

private val quantityWords = "(?:یه|یک|دو|سه|چهار|پنج|شش|هفت|هشت|نه|ده|یازده|دوازده|سیزده|چهارده|پانزده|بیست|[0-9]{1,3})"
private val quantityUnits = "(?:تا|کیلو|کیلوگرم|کیلوگرمی|کیلویی|گرم|گرمی|بسته|بسته‌ای|عددی|عدد|بطری|قوطی|شانه|دسته|جعبه|لیوان|قرص|ورق|کارتن|کیسه)"
internal val quantityPrefix = Regex("^\\s*$quantityWords\\s*$quantityUnits?\\s+")

/** The noun of a shopping row without its leading amount: «دو تا شیر» → «شیر». */
fun itemNoun(label: String): String = label.replaceFirst(quantityPrefix, "").trim().ifEmpty { label }

enum class ListKind(val title: String) {
    SHOPPING("خرید"), TASK("برنامه"), WAITING("منتظر پاسخ"), JOURNAL("روزنگار")
}

private val spaces = Regex("[\\s\\u200c\\u00a0]+")
private val marks = Regex("[\\u064b-\\u065f\\u0640]")
private val punctuation = Regex("[،,؛;؟?!.«»]")
fun latinDigits(s: String) = buildString {
    for (c in s) append(c.digitToIntOrNull()?.digitToChar() ?: c)
}
fun normalize(text: String): String = latinDigits(text).lowercase()
    .replace('ي', 'ی').replace('ى', 'ی').replace('ك', 'ک')
    .replace(marks, "").replace(punctuation, " ").replace(spaces, " ").trim()

fun interface CommandRule {
    fun match(text: String, now: LocalDateTime): Plan?
}

private val draft = Regex("""^به\s+(.+?)(?:\s+(?:توی?|در)\s+(واتساپ|واتس‌اپ|پیامک))?\s+(?:بگو|پیام بده|بنویس)\s+(.+)$""")
private val negative = Regex("""(?:^| )(?:نکن|نذار|نگذار|نخر|نمی خوام|نمیخوام|نده|نفرست|نزن|نخوام|نکنید|اضافه نکن)(?: |$)""")
private val contact = Regex("""^(?:شماره )?(\+?[0-9 ]+) (?:رو |را )?(?:به اسم |با نام |به نام )(.+?) (?:ذخیره|ثبت|اضافه) کن$""")
private val music = Regex("""^(.*?)(?:رو |را )?(?:برام )?(?:پخش کن|بذار گوش بدم)$""")
private val items = Regex("""^(?:لیست خرید[: ]+|بخر |خرید[: ]+)(.+)|^(.+?) (?:رو |را )?(?:به (?:لیست )?خریدم? اضافه کن|می خوام بخرم|میخوام بخرم)$""")
private val track = Regex("""^(?:دیروز |امروز )?به (.+?) پیام دادم(?: اگه تا (فردا|پس فردا) جواب نداد یادم (?:بنداز|بندازید))?$""")
private val journalAdd = Regex("""^\s*(?:یادداشت کن|توی روزنگار بنویس|به روزنگار اضافه کن|برای روزنگار بنویس|روزنگار)\s*[:،,\-]?\s+(.+)$""")
private val adjust = Regex("""^(?:فقط )?(.+?) (?:رو |را )?($quantityWords(?:\s*$quantityUnits)?) کن$""")
private val removeRow = Regex("""^(.+?) (?:رو |را )?(?:حذف کن|پاک کن|بردار)$""")
private val arrival = Regex("""^وقتی (?:رسیدم به|رسیدم|به) (.+?) (?:رو )?(?:لیستم|لیست خریدم|لیست خریدمو|لیستمو|لیستم رو|لیست خرید|خریدمو|خریدم) (?:رو |را )?(?:نشون بده|نشونم بده|نشان بده|باز کن|باز کن برام|یادم بنداز)$""")

private fun personal(raw: String, now: LocalDateTime): Plan? {
    val s = normalize(raw)
    contact.matchEntire(s)?.let {
        val number = it.groupValues[1].replace(" ", "")
        if (!number.matches(Regex("""(?:09\d{9}|\+989\d{9})"""))) return Plan.Ask("شماره موبایل را با ۰۹ یا ‎+۹۸ وارد کن.")
        return Plan.Contact(it.groupValues[2], number)
    }
    arrival.matchEntire(s)?.let {
        val place = it.groupValues[1].trim()
        if (place.length in 1..40) return Plan.OnArrival(place)
    }
    adjust.matchEntire(s)?.let {
        val item = it.groupValues[1].trim()
        if (item.length in 1..60) return Plan.Quantity(item, it.groupValues[2].trim())
    }
    removeRow.matchEntire(s)?.let {
        val item = it.groupValues[1].trim().removePrefix("فقط ").trim()
        if (item.length in 1..60 && item !in setOf("همه", "همش", "لیست", "لیست خرید", "خرید")) {
            return Plan.Remove(ListKind.SHOPPING, item)
        }
    }
    if ("جواب ندادن" in s || "جواب نگرفتم" in s || "منتظر پاسخ" in s || "پیام های بی جواب" in s)
        return Plan.Show(ListKind.WAITING)
    if (s in setOf(
            "روزنگار", "روزنگار امروز", "روزنگارم", "امروز چی کار کردم", "امروز چیکار کردم",
            "امروز چه کارهایی کردم", "خلاصه امروز", "گزارش امروز", "خلاصه کارهای امروز", "مرور امروز"
        )) return Plan.Show(ListKind.JOURNAL)
    track.matchEntire(s)?.let {
        val after = when (it.groupValues[2]) { "فردا" -> 1L; "پس فردا" -> 2L; else -> null }
        return Plan.Add(ListKind.WAITING, listOf(it.groupValues[1]),
            after?.let { days -> now.toLocalDate().plusDays(days).atTime(9, 0) })
    }
    items.matchEntire(latinDigits(raw).replace('\u200c', ' '))?.let {
        val parts = (it.groupValues[1] + it.groupValues[2]).split(Regex("""\s*[،,؛]\s*|\s+و\s+"""))
            .map { p -> p.trim() }.filter { p -> p.isNotEmpty() }.distinctBy(::normalize)
        if (parts.isNotEmpty()) return Plan.Add(ListKind.SHOPPING, parts)
    }
    if (s.startsWith("لیست خرید") || s == "خرید" || s.startsWith("خریدهامو نشون"))
        return Plan.Show(ListKind.SHOPPING)
    if (s in setOf("برنامه", "کارها", "برنامه امروز", "امروز چه کارهایی دارم", "برنامه هفته"))
        return Plan.Show(ListKind.TASK)
    if (s.startsWith("کار ") || s.startsWith("یادم بنداز ") || s.startsWith("این هفته باید "))
        return Plan.Add(ListKind.TASK, listOf(s.removePrefix("کار ").removePrefix("یادم بنداز ")))
    return null
}

private fun audio(raw: String): Plan? {
    val s = normalize(raw)
    return when (s) {
        "مکث", "مکث کن", "توقف", "آهنگ رو قطع کن" -> Plan.Control.PAUSE
        "ادامه بده", "پخش رو ادامه بده" -> Plan.Control.RESUME
        "بعدی", "آهنگ بعدی", "آهنگ بعدی رو پخش کن" -> Plan.Control.NEXT
        else -> music.matchEntire(s)?.let {
            val query = it.groupValues[1].trim().replace(
                Regex("""^(?:از آهنگام |از آهنگ های گوشی |از آهنگامون )?(?:یه |یک )?(?:آهنگ|موزیک|موسیقی)(?:ی)?(?: از)?(?: |$)"""), ""
            ).trim()
            Plan.Music(query)
        }
    }
}

class CommandEngine(
    private val clock: Clock = Clock.systemDefaultZone(),
    private val rules: List<CommandRule> = listOf(
        CommandRule(TaskPlanner::parse), CommandRule(::personal), CommandRule(ClockParser::parse), CommandRule { raw, _ -> audio(raw) }
    )
) {
    fun parse(input: String, prefix: String = ""): Plan {
        val raw = input.trim()
        if (raw.isEmpty() || raw.length > 500) return Plan.Ask("یک فرمان کوتاه بنویس یا بگو.")
        val s = normalize(raw)
        if (s in setOf("لغو", "لغو کن", "بی خیال", "ولش کن")) return Plan.Control.CANCEL
        // Everything after the message verb is data, even when it resembles a command.
        if (prefix.isEmpty()) draft.matchEntire(raw)?.let {
            val (name, channel, body) = it.destructured
            return Plan.Draft(name, body, channel.startsWith("وات"))
        }
        // «یادداشت کن امروز …»: the rest of the sentence is the user's journal text, never a command.
        if (prefix.isEmpty()) journalAdd.matchEntire(raw)?.let {
            val parts = it.groupValues[1].split(Regex("[.؛\\n]+")).map { p -> p.trim() }.filter { p -> p.isNotEmpty() }.take(8)
            if (parts.isNotEmpty()) return Plan.Add(ListKind.JOURNAL, parts)
        }
        if (negative.containsMatchIn(s)) return Plan.Control.CANCEL
        val request = if (prefix.isEmpty()) raw else "$prefix $raw"
        val now = LocalDateTime.now(clock)
        return rules.firstNotNullOfOrNull { it.match(request, now) }
            ?: Plan.Ask("فرمان را نشناختم. مثلاً بگو «فردا ساعت هفت صبح بیدارم کن».", kind = AskKind.UNKNOWN)
    }
}
