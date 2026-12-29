package com.shenava.offlineasr.assistant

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
        if (repeating.containsMatchIn(s)) return Plan.Ask("فعلاً فقط زنگ یک‌باره پشتیبانی می‌شود. برای چه روز و ساعتی؟", "آلارم")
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
