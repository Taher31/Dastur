package com.shenava.offlineasr.assistant

/**
 * Draft correction: «نه، ساعت پنج» revises the time of the previous draft/confirmation
 * instead of starting a new command. Only deterministic token substitution is used here;
 * the revised sentence then goes through the normal rule engine (and model, if needed).
 */
object Revision {
    private val periods = setOf("صبح", "بامداد", "ظهر", "بعدازظهر", "عصر", "شب", "نیمهشب")
    private val numberWords = setOf(
        "صفر", "یک", "یه", "دو", "سه", "چهار", "چار", "پنج", "شش", "شیش", "هفت", "هشت", "نه",
        "ده", "یازده", "دوازده", "سیزده", "چهارده", "پانزده", "شانزده", "هفده", "هجده", "نوزده",
        "بیست", "سی", "چهل", "پنجاه", "شصت",
    )
    private val tens = setOf("بیست", "سی", "چهل", "پنجاه")
    private val digits = Regex("[0-9]{1,2}")
    private val digital = Regex("[0-9]{1,2}:[0-9]{2}")

    private fun isNumber(token: String) = token in numberWords || digits.matches(token)

    /** Returns the revised sentence or null when [correction] is not a «نه …» time fix. */
    fun revise(original: String, correction: String): String? {
        val c = correction.trim()
        if (!c.startsWith("نه")) return null
        val rest = c.removePrefix("نه").trimStart(' ', '،', ',', '؛', ';', ':', '.', '،').trim()
        if (rest.isEmpty() || rest.length > 60) return null

        val base = prepare(original)
        val tokens = base.split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null

        var hour = tokens.indexOf("ساعت")
        if (hour >= 0) {
            hour += 1
        } else {
            hour = tokens.indexOfFirst { digital.matches(it) || digits.matches(it) }
            if (hour < 0) return null
        }
        if (hour >= tokens.size || !(isNumber(tokens[hour]) || digital.matches(tokens[hour]))) return null

        var start = hour
        while (start > 0 && tokens[start - 1] == "ساعت") start--
        var end = hour
        while (end + 1 < tokens.size) {
            val next = tokens[end + 1]
            if (next in periods) {
                end++
                continue
            }
            if (next == "و") {
                val after = tokens.getOrNull(end + 2) ?: break
                if (after == "ربع" || after == "نیم" || isNumber(after)) {
                    end += 2
                    if (after in tens && tokens.getOrNull(end + 1) == "و" && tokens.getOrNull(end + 2)?.let { isNumber(it) || it == "ربع" || it == "نیم" } == true) {
                        end += 2
                    }
                    continue
                }
                break
            }
            if (next == "دقیقه") {
                end++
                continue
            }
            break
        }

        val oldPeriod = tokens.subList(start, end + 1).firstOrNull { it in periods }
        val fixed = prepare(rest)
        val fixedTokens = fixed.split(' ').filter { it.isNotEmpty() }
        if (fixedTokens.isEmpty()) return null
        val hasPeriod = fixedTokens.any { it in periods }
        val hasHour = fixedTokens.any { it == "ساعت" || digital.matches(it) || isNumber(it) || it == "ربع" || it == "نیم" }
        var replacement = if (hasHour) fixed else "ساعت $fixed"
        if (!hasPeriod && oldPeriod != null) replacement = "$replacement $oldPeriod"

        val out = tokens.toMutableList()
        out.subList(start, end + 1).clear()
        out.addAll(minOf(start, out.size), replacement.split(' ').filter { it.isNotEmpty() })
        return out.joinToString(" ")
    }

    private fun prepare(text: String) = normalize(
        text.replace("بعد از ظهر", "بعدازظهر").replace("نیمه شب", "نیمهشب").replace("پس فردا", "پسفردا")
    )
}
