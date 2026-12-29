package com.shenava.offlineasr.assistant

import java.time.DayOfWeek
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockParserTest {
    private val now = LocalDateTime.of(2026, 12, 31, 5, 0)
    private fun parse(text: String) = ClockParser.parse(text, now)
    private fun answer(command: String, reply: String): Plan? {
        val ask = parse(command) as Plan.Ask
        assertTrue(ask.prefix.isNotBlank())
        return parse("${ask.prefix} $reply")
    }

    @Test fun tomorrowIsNotTheNextOccurrenceOfThatHour() {
        val alarm = Plan.Alarm(LocalDateTime.of(2027, 1, 1, 7, 15))
        assertEquals(alarm, answer("فردا صبح بیدارم کن", "هفت و ربع"))
        assertEquals(alarm, answer("فردا برای صبح برام آلارم ست کن", "ساعت هفت و ربع صبح"))
        assertEquals(alarm, parse("فردا برای ۰۷:۱۵ زنگ بذار"))
        assertEquals(alarm, answer("آلارم فردا هفت و ربع", "صبح"))
    }

    @Test fun naturalAndNumericClockTimes() {
        assertEquals(Plan.Alarm(now.plusHours(1).plusMinutes(30)), parse("شیش و نیم صبح بیدارم کن"))
        assertEquals(Plan.Alarm(now.withHour(17)), answer("آلارم ساعت پنج", "بعد از ظهر"))
        assertEquals(Plan.Alarm(now.withHour(12)), answer("آلارم دوازده", "ظهر"))
        assertEquals(Plan.Alarm(now.withHour(21).withMinute(25)), parse("آلارم ساعت نه و بیست و پنج شب"))
        assertEquals(Plan.Alarm(now.plusDays(2).withHour(22)), parse("پس‌فردا ساعت ٢٢:٠٠ بیدارم کن"))
        assertEquals(Plan.Alarm(now.plusDays(1).withHour(4)), parse("آلارم چهار صبح"))
        assertTrue(parse("آلارم امروز چهار صبح") is Plan.Ask)
    }

    @Test fun durationsHaveUnitsAndBounds() {
        assertEquals(Plan.Timer(600), parse("تایمر ده دقیقه‌ای بذار"))
        assertEquals(Plan.Timer(600), parse("ده دقیقه دیگه تایمر تموم شه"))
        assertEquals(Plan.Timer(90), parse("یه تایمر یک دقیقه و ۳۰ ثانیه بذار"))
        assertEquals(Plan.Timer(1500), answer("تایمر بذار", "بیست و پنج دقیقه"))
        assertEquals(Plan.Timer(1800), parse("نیم ساعت تایمر بزار"))
        assertEquals(Plan.Timer(5400), parse("تایمر یک ساعت و نیم"))
        assertEquals(Plan.Timer(86400), parse("تایمر ۲۴ ساعت"))
    }

    @Test fun ambiguousInvalidOrCompoundCommandsNeverDispatch() {
        listOf(
            "تایمر منفی دو دقیقه", "تایمر -۵ دقیقه", "تایمر ۱٫۵ ساعت", "تایمر ۰ ثانیه",
            "تایمر 999999999999999 ساعت", "تایمر ۲۴ ساعت و ۱ ثانیه", "تایمر ده",
            "تایمر ده دقیقه و دو دقیقه", "تایمر ده دقیقه نذار", "آلارم 25:00", "آلارم 07:60",
            "آلارم ۰۷:۱", "فردا صبح ساعت ۱۹ بیدارم کن", "فردا ساعت شش صبح بیدارم نکن",
            "شنبه ساعت هفت صبح بیدارم کن", "هر شنبه بیدارم کن", "هر شنبه ساعت هفت و هشت صبح بیدارم کن",
            "فردا و پس فردا ۷ صبح آلارم بذار",
            "تایمر ۱ دقیقه و آلارم ساعت ۱۸", "آلارم ساعت هفت و هشت صبح",
            "آلارم هفت صبح و شیر بخر", "آلارم برای هفت صبح و هشت شب"
        ).forEach { assertTrue(it, parse(it) is Plan.Ask) }
    }

    @Test fun weeklyAlarmsUseOnlyTheRequestedWeekdays() {
        assertEquals(Plan.Weekly(7, 0, listOf(DayOfWeek.SATURDAY)), parse("هر شنبه ساعت هفت صبح بیدارم کن"))
        assertEquals(Plan.Weekly(7, 0, listOf(DayOfWeek.SATURDAY)), parse("شنبه‌ها ساعت هفت صبح بیدارم کن"))
        assertEquals(
            Plan.Weekly(6, 30, listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY)),
            parse("هر دوشنبه و چهارشنبه ساعت شش و نیم صبح آلارم بذار"),
        )
        assertEquals(Plan.Weekly(8, 0, DayOfWeek.values().toList()), parse("هر روز ساعت ۸ صبح بیدارم کن"))
        val ask = parse("هر شنبه ساعت ۷ بیدارم کن") as Plan.Ask
        assertEquals(Plan.Weekly(7, 0, listOf(DayOfWeek.SATURDAY)), parse("${ask.prefix} صبح"))
    }

    @Test fun unrelatedCommandsDoNotClaimClockActions() {
        listOf("فردا ساعت پنج جلسه دارم", "به علی زنگ بزن", "آهنگ فلانی رو پخش کن", "")
            .forEach { assertNull(it, parse(it)) }
    }
}
