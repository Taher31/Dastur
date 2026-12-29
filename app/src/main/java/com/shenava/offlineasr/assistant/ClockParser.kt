package com.shenava.offlineasr.assistant

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime

/** Parses one command into a local wall time or a duration. Never schedules anything. */
object ClockParser {
    private val request = Regex(
        """(?<!\S)(?:آلارم|الارم|هشدار|بیدارم|زنگ(?= (?:ساعت|بذار|بگذار|بزار|تنظیم|بیدارباش))|تایمر|شمارش معکوس)(?!\S)"""
    )
    private val invalid = Regex("""[−+\-/٫]|\d[.,،]\d""")
    private val repeating = Regex("""(?<!\S)هر|تکرار|شنبه|جمعه|هفتگی|روزانه""")
    private val numbers = ("صفر یک دو سه چهار پنج شش هفت هشت نه ده یازده دوازده " +
        "سیزده چهارده پانزده شانزده هفده هجده نوزده").split(" ")
        .mapIndexed { n, word -> word to n }.toMap() +
        mapOf("یه" to 1, "چار" to 4, "شیش" to 6, "بیست" to 20, "سی" to 30,
            "چهل" to 40, "پنجاه" to 50, "شصت" to 60)
    private val digits = Regex("[0-9]{1,5}")
    private val digitalTime = Regex("([0-9]{1,2}):([0-9]{2})")
    private val filler = setOf("لطفا", "لطفاً", "برای", "واسه", "برام", "من", "رو", "را", "بذار",
        "بگذار", "بزار", "کن", "بکن", "تنظیم", "ست", "بیدارباش", "میخوام", "می", "خوام")
    private val days = mapOf("امروز" to 0, "فردا" to 1, "پسفردا" to 2)
    internal val periods = setOf("صبح", "بامداد", "ظهر", "بعدازظهر", "عصر", "شب", "نیمهشب")
    private val units = mapOf("ساعت" to 3600, "دقیقه" to 60, "ثانیه" to 1)
    private val timerFillers = setOf("ای", "دیگه", "دیگر", "تموم", "تمام", "شه", "شود")

    fun parse(text: String, now: LocalDateTime): Plan? {
        val s = normalize(text.replace('\u200c', ' ')).replace("پس فردا", "پسفردا")
            .replace("بعد از ظهر", "بعدازظهر").replace("نیمه شب", "نیمهشب").replace("امشب", "امروز شب")
        val actions = request.findAll(s).toList()
        if (actions.isEmpty()) return null
        if (actions.size != 1 || invalid.containsMatchIn(text)) return retry()
        if (repeating.containsMatchIn(s)) return weekly(s, text, now)
        val action = actions.single()
        // «یه تایمر» has an article, but «ساعت یک بیدارم کن» has an hour.
        val before = s.substring(0, action.range.first)
        val body = (if (action.value == "بیدارم" || before.endsWith("ساعت یک ")) before
            else before.removeSuffix("یه ").removeSuffix("یک ")) + s.substring(action.range.last + 1)
        val words = body.split(" ").filter { it.isNotBlank() && it !in filler }
        return when (action.value) {
            "تایمر", "شمارش معکوس" -> timer(words)
            else -> alarm(words.filterNot { it == "ساعت" }, now)
        }
    }

    private fun retry() = Plan.Ask("فقط یک درخواست با زمان دقیق بگو، مثلاً «فردا ساعت هفت صبح بیدارم کن».")

    private val weekdays = mapOf(
        "شنبه" to DayOfWeek.SATURDAY, "یکشنبه" to DayOfWeek.SUNDAY, "دوشنبه" to DayOfWeek.MONDAY,
        "سه‌شنبه" to DayOfWeek.TUESDAY, "چهارشنبه" to DayOfWeek.WEDNESDAY,
        "پنجشنبه" to DayOfWeek.THURSDAY, "جمعه" to DayOfWeek.FRIDAY,
    )

    /**
     * «هر شنبه ساعت هفت صبح بیدارم کن» / «شنبه‌ها …» / «هر روز ساعت ۸ …».
     * A single weekday without «هر» or plural stays a clarification, never a guess.
     */
    private val weekdayNames = "شنبه|یکشنبه|دوشنبه|سه‌شنبه|چهارشنبه|پنجشنبه|جمعه"
    private val dayList = Regex("""(?:هر\s+)?(?:$weekdayNames)(?:\s*ها)?(?:\s*(?:و|،|,)\s*(?:هر\s+)?(?:$weekdayNames)(?:\s*ها)?)*""")

    private fun weekly(s: String, original: String, now: LocalDateTime): Plan {
        val merged = s.replace(Regex("""(?<!\S)(یک|دو|سه|چهار|پنج) شنبه(?!\S)"""), "$1شنبه")
        val tokens = merged.split(' ').filter { it.isNotEmpty() }
        val days = tokens.mapNotNull { weekdays[it.removeSuffix("ها")] }.toSet()
        val daily = "هر روز" in merged || "روزانه" in merged || "همه روزها" in merged
        val explicit = daily || "هر" in tokens || "هفتگی" in tokens ||
            tokens.any { it.endsWith("ها") && weekdays.containsKey(it.removeSuffix("ها")) } ||
            tokens.zipWithNext().any { (day, suffix) -> suffix == "ها" && weekdays.containsKey(day) }
        if (!explicit || (!daily && days.isEmpty())) {
            return Plan.Ask("فعلاً فقط زنگ یک‌باره پشتیبانی می‌شود. برای چه روز و ساعتی؟", "آلارم")
        }
        val actions = request.findAll(merged).toList()
        if (actions.size != 1 || invalid.containsMatchIn(original)) return retry()
        val action = actions.single()
        val before = merged.substring(0, action.range.first)
        val body = dayList.replace(before + merged.substring(action.range.last + 1), " ")
        val words = body.split(' ').filter { w ->
            w.isNotBlank() && w !in filler && w !in setOf("هر", "ها", "هفتگی", "روزانه", "روز", "ساعت")
        }
        val foundPeriods = words.filter { it in periods }.distinct()
        if (foundPeriods.size > 1) return retry()
        val clock = words.filterNot { it in periods }
        val dayLabel = if (daily) "هر روز" else days.sortedBy { it.value }.joinToString(" و ") { "هر ${dayName(it)}" }
        if (clock.isEmpty()) {
            return Plan.Ask("$dayLabel چه ساعتی؟", "آلارم $dayLabel")
        }
        // Resolve against tomorrow so any valid wall time works regardless of today's clock.
        val prefix = "آلارم $dayLabel ساعت ${clock.joinToString(" ")}"
        val resolved = resolveTime(clock, foundPeriods.singleOrNull(), now.toLocalDate().plusDays(1), now, prefix)
        return when (resolved) {
            is Plan.Alarm -> Plan.Weekly(
                resolved.at.hour, resolved.at.minute,
                (if (daily) weekdays.values.toSet() else days).sortedBy { it.value },
            )
            is Plan.Ask -> resolved
            else -> retry()
        }
    }

    internal fun dayName(day: DayOfWeek): String = weekdays.entries.firstOrNull { it.value == day }?.key ?: day.name

    private fun number(words: List<String>): Int? {
        if (words.size == 1) {
            val word = words.single()
            return numbers[word] ?: word.takeIf { digits.matches(it) }?.toInt()
        }
        if (words.size != 3 || words[1] != "و") return null
        val tens = numbers[words[0]] ?: return null
        val ones = numbers[words[2]] ?: return null
        return (tens + ones).takeIf { tens in 20..50 && tens % 10 == 0 && ones in 1..9 }
    }

    private fun timer(words: List<String>): Plan {
        if (words.isEmpty()) return Plan.Ask("تایمر چند دقیقه یا چند ثانیه باشد؟", "تایمر")
        val parts = words.filterNot { it in timerFillers }
            .map { it.removeSuffix("ای") }
        var total = 0
        var previous = 86401
        var start = 0
        // Consume every token. Units must decrease so duplicate durations cannot silently add up.
        while (start < parts.size) {
            var end = start
            while (end < parts.size && parts[end] !in units) end++
            val unit = parts.getOrNull(end)?.let { units[it] }
            val amount = parts.subList(start, end)
            val fraction = when (amount.joinToString(" ")) {
                "نیم" -> 2
                "ربع", "یک ربع", "یه ربع" -> 4
                else -> null
            }
            if (unit == null) {
                if (previous == 3600 && fraction != null) total += 3600 / fraction
                else if (start == 0 && fraction == 4) total = 900
                else return retry()
                break
            }
            if (unit >= previous) return retry()
            total += if (fraction != null && unit % fraction == 0) unit / fraction
                else (number(amount) ?: return retry()) * unit
            previous = unit
            if (end >= parts.lastIndex) break
            if (parts[end + 1] != "و" || end + 2 >= parts.size) return retry()
            start = end + 2
        }
        return if (total in 1..86400) Plan.Timer(total)
        else Plan.Ask("مدت تایمر باید بین یک ثانیه و ۲۴ ساعت باشد.")
    }

    private fun alarm(words: List<String>, now: LocalDateTime): Plan {
        val dates = words.filter { it in days }
        val periodsFound = words.filter { it in periods }.distinct()
        if (dates.size > 1 || periodsFound.size > 1) return retry()
        val day = dates.singleOrNull()
        val period = periodsFound.singleOrNull()
        val clock = words.filterNot { it in days || it in periods }
        val context = listOfNotNull(day, period).joinToString(" ")
        if (clock.isEmpty()) {
            return Plan.Ask("$context چه ساعتی؟".trim(), "آلارم $context".trim())
        }
        val date = day?.let { now.toLocalDate().plusDays(days.getValue(it).toLong()) }
        val prefix = "آلارم $context ${clock.joinToString(" ")}".replace("  ", " ")
        return resolveTime(clock, period, date, now, prefix) ?: retry()
    }

    internal fun isTimeWord(word: String) = word in numbers || digits.matches(word) ||
        digitalTime.matches(word) || word == "و" || word == "نیم" || word == "ربع" || word == "دقیقه"

    /** A task and an alarm use identical rules for ambiguous times and day rollover. */
    internal fun resolveTime(
        clock: List<String>, period: String?, date: LocalDate?, now: LocalDateTime, prefix: String
    ): Plan? {
        if (clock.isEmpty()) return null
        val digital = clock.singleOrNull()?.let { digitalTime.matchEntire(it) }
        val (h, m) = if (digital != null) {
            digital.groupValues[1].toInt() to digital.groupValues[2].toInt()
        } else spokenTime(clock) ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        val hour = when (period) {
            "صبح", "بامداد" -> if (h <= 11) h else return null
            "ظهر" -> if (h == 12) h else return null
            "نیمهشب" -> if (h == 12 || h == 0) 0 else return null
            "عصر", "بعدازظهر", "شب" -> when (h) {
                in 1..11 -> h + 12
                in 13..23 -> h
                else -> return null
            }
            else -> {
                if (h in 1..12 && digital?.value?.startsWith("0") != true) {
                    val question = if (h == 12) "ظهر یا نیمه‌شب؟" else "صبح یا بعدازظهر؟"
                    return Plan.Ask(question, prefix)
                }
                h
            }
        }
        val at = (date ?: now.toLocalDate()).atTime(hour, m)
        if (at > now) return Plan.Alarm(at)
        if (date == null) return Plan.Alarm(at.plusDays(1))
        return Plan.Ask("این ساعت گذشته است. درخواست را با زمان جدید بگو.")
    }

    private fun spokenTime(clock: List<String>): Pair<Int, Int>? {
        number(clock)?.let { return it to 0 }
        val split = if (clock.first() == "بیست" && number(clock.take(3)) != null) 3 else 1
        if (clock.getOrNull(split) != "و") return null
        val hour = number(clock.take(split)) ?: return null
        val rest = clock.drop(split + 1)
        val minute = when (rest.singleOrNull()) {
            "ربع" -> 15
            "نیم" -> 30
            else -> number(if (rest.lastOrNull() == "دقیقه") rest.dropLast(1) else rest) ?: return null
        }
        if (minute in 1..9 && rest.lastOrNull() != "دقیقه") return null
        return hour to minute
    }
}
