package com.shenava.offlineasr.assistant

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.TemporalAdjusters.nextOrSame

object TaskPlanner {
    private val weekdays = listOf("دوشنبه", "سهشنبه", "چهارشنبه", "پنجشنبه", "جمعه", "شنبه", "یکشنبه")
    private val relative = mapOf("امروز" to 0L, "فردا" to 1L, "پسفردا" to 2L)
    private val marker = Regex("""(?:^| )(?:یادم بنداز|یادم بینداز|یادآوری کن|یاداوری کن|باید)(?= |$)""")
    private val event = Regex("""(?:^| )(?:جلسه|قرار|ملاقات|وقت دکتر)(?= |$)""")
    private val other = Regex("""(?:^| )(?:آلارم|الارم|هشدار|تایمر|بیدارم|شمارش معکوس|زنگ بذار|پیام دادم|پیام بده|بگو|پخش کن|بذار گوش بدم|لیست خرید|نکن|نذار|لغو)(?= |$)""")
    private val unsupported = Regex("""(?:^| )(?:هر|دقیقه دیگه|ساعت دیگه|تکرار|قبل|بعد)(?= |$)""")
    private val splitWeekday = Regex("""(?<!\S)(یک|دو|سه|چهار|پنج) شنبه(?!\S)""")

    // «هفته آینده …» (the Saturday that starts next week), «آخر هفته …» (upcoming Friday) and
    // their next-week variants. They become the task's due date; a missing clock is asked next.
    private val nextWeekend = Regex("""(?:^| )آخر ?هفته (?:آینده|اینده|بعد|دیگه)(?= |$)""")
    private val weekend = Regex("""(?:^| )آخر ?هفته(?= |$)""")
    private val nextWeek = Regex("""(?:^| )هفته (?:آینده|اینده|بعد|دیگه)(?= |$)""")

    fun parse(text: String, now: LocalDateTime): Plan? {
        // A reply such as «ساعت پنج» after «برای چه ساعتی…» repeats the keyword.
        val s = normalize(text).replace(Regex("ساعت\\s+ساعت"), "ساعت")
        if (!s.startsWith("کار ") && !marker.containsMatchIn(s) && !event.containsMatchIn(s)) return null
        if (other.containsMatchIn(s)) return null
        val initialBody = s.removePrefix("کار ").removePrefix("این هفته ").replace(marker, " ")
            .replace("پس فردا", "پسفردا").replace(splitWeekday, "$1شنبه")
            .replace("بعد از ظهر", "بعدازظهر").replace("نیمه شب", "نیمهشب").replace("امشب", "امروز شب")
        val today = now.toLocalDate()
        // Iranian week starts on Saturday. From Saturday the "next week" starts seven days later;
        // on any other day it starts at the coming Saturday (Thursday → two days later).
        val comingSaturday = today.with(nextOrSame(DayOfWeek.SATURDAY))
        val nextWeekStart = if (comingSaturday == today) comingSaturday.plusWeeks(1) else comingSaturday
        val weekDate: LocalDate?
        var body = initialBody
        when {
            nextWeekend.containsMatchIn(body) -> {
                weekDate = nextWeekStart.with(nextOrSame(DayOfWeek.FRIDAY))
                body = nextWeekend.replace(body, " ")
            }
            weekend.containsMatchIn(body) -> {
                weekDate = today.with(nextOrSame(DayOfWeek.FRIDAY))
                body = weekend.replace(body, " ")
            }
            nextWeek.containsMatchIn(body) -> {
                weekDate = nextWeekStart
                body = nextWeek.replace(body, " ")
            }
            else -> weekDate = null
        }
        body = body.replace(Regex("\\s+"), " ").trim()
        if (unsupported.containsMatchIn(body) || text.contains('−') || text.contains('-')) return retry()
        val words = body.split(' ').filter { it.isNotBlank() }
        val dates = words.filter { it in relative || it in weekdays }
        val periods = words.filter { it in ClockParser.periods }.distinct()
        if (dates.size > 1 || periods.size > 1 || words.count { it == "ساعت" } > 1) return retry()
        val date = dates.singleOrNull()?.let { day ->
            relative[day]?.let { today.plusDays(it) }
                ?: today.with(nextOrSame(DayOfWeek.of(weekdays.indexOf(day) + 1)))
        } ?: weekDate
        val title = words.filterNot { it in dates || it in periods }.toMutableList()
        val hour = title.indexOf("ساعت")
        val start = if (hour >= 0) hour else title.indexOfFirst { ':' in it && ClockParser.isTimeWord(it) }
        val clock = if (start >= 0) {
            if (hour >= 0) title.removeAt(start)
            title.drop(start).takeWhile { ClockParser.isTimeWord(it) }.also {
                title.subList(start, start + it.size).clear()
            }
        } else emptyList()
        if (title.any { ':' in it } || title.firstOrNull() == "و") return retry()
        val name = title.joinToString(" ").removeSuffix(" دارم").trim()
        if (name.isEmpty()) return Plan.Ask("موضوع کار یا قرار چیست؟", s)
        if (clock.isEmpty()) {
            if (date == null && periods.isEmpty() && start == -1) return task(name, null)
            return Plan.Ask("برای چه ساعتی ثبت کنم؟", if (hour < 0) "$s ساعت" else s)
        }
        return when (val resolved = ClockParser.resolveTime(clock, periods.singleOrNull(), date, now, s)) {
            is Plan.Alarm -> task(name, resolved.at)
            is Plan.Ask -> resolved
            else -> retry()
        }
    }

    private fun task(name: String, due: LocalDateTime?) = Plan.Add(ListKind.TASK, listOf(name), due)
    private fun retry() = Plan.Ask("یک کار با یک زمان مشخص بگو، مثلاً «فردا ساعت پنج عصر جلسه دارم».")

    /** Every existing start reserves 30 minutes, even if it is off the half-hour grid. */
    fun propose(now: LocalDateTime, busy: List<LocalDateTime>, pending: List<Long>): Map<Long, LocalDateTime> {
        val result = linkedMapOf<Long, LocalDateTime>()
        val ids = pending.distinct().iterator()
        var date = now.toLocalDate()
        val last = date.with(nextOrSame(DayOfWeek.FRIDAY))
        while (date <= last && ids.hasNext()) {
            for (index in 0 until 16) {
                if (!ids.hasNext()) break
                val slot = date.atTime(9, 0).plusMinutes(index * 30L)
                if (slot <= now) continue
                val lower = slot.minusMinutes(30)
                val upper = slot.plusMinutes(30)
                if (busy.none { it > lower && it < upper }) result[ids.next()] = slot
            }
            date = date.plusDays(1)
        }
        return result
    }
}
