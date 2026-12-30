package com.shenava.offlineasr.assistant

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskPlannerTest {
    private val now = LocalDateTime.of(2026, 12, 31, 8, 0) // Thursday
    private fun parse(text: String) = TaskPlanner.parse(text, now)
    private fun task(name: String, due: LocalDateTime?) = Plan.Add(ListKind.TASK, listOf(name), due)

    @Test fun appointmentsAcrossTheYearBoundary() {
        assertEquals(task("با رضا جلسه", now.plusDays(1).withHour(17)), parse("فردا ساعت پنج عصر با رضا جلسه دارم"))
        assertEquals(task("با رضا جلسه", now.plusDays(5).withHour(16)), parse("سه‌شنبه ساعت چهار عصر با رضا جلسه دارم"))
        assertEquals(task("به علی زنگ بزنم", now.plusDays(1).withHour(9)),
            parse("فردا ساعت ۹ صبح یادم بنداز به علی زنگ بزنم"))
        assertEquals(task("به علی پیام بدم", null), parse("این هفته باید به علی پیام بدم"))
    }

    @Test fun weekRelativeAppointmentsBecomeTaskDeadlines() {
        // Thursday 2026-12-31: the week starts Saturday, so «هفته آینده» begins Saturday 2027-01-02
        // and its Friday is 2027-01-08; «آخر هفته» is the coming Friday 2027-01-01.
        val ask = parse("هفته آینده با آبفا قرار داریم") as Plan.Ask
        assertEquals("برای چه ساعتی ثبت کنم؟", ask.question)
        assertEquals(task("با آبفا قرار داریم", LocalDateTime.of(2027, 1, 2, 17, 0)), parse("${ask.prefix} ساعت ۵ عصر"))
        assertEquals(task("با آبفا قرار داریم", LocalDateTime.of(2027, 1, 2, 10, 0)),
            parse("هفته آینده با آبفا قرار داریم ساعت ده صبح"))
        assertEquals(task("با دوستان قرار داریم", LocalDateTime.of(2027, 1, 1, 6, 0)),
            parse("آخر هفته با دوستان قرار داریم ساعت ۶ صبح"))
        assertEquals(task("با خانواده قرار داریم", LocalDateTime.of(2027, 1, 8, 17, 0)),
            parse("آخر هفته آینده با خانواده قرار داریم ساعت ۵ عصر"))
        // The reply may repeat «ساعت»: the prefix ends with it and the reply starts with it.
        assertEquals(task("با آبفا قرار داریم", LocalDateTime.of(2027, 1, 2, 10, 0)),
            parse("هفته آینده با آبفا قرار داریم ساعت ساعت ۱۰ صبح"))
        // Two days later it is Saturday: «هفته آینده» now starts on 2027-01-09.
        val sat = LocalDateTime.of(2027, 1, 2, 9, 0)
        assertEquals(task("با آبفا قرار داریم", LocalDateTime.of(2027, 1, 9, 10, 0)),
            TaskPlanner.parse("هفته آینده با آبفا قرار داریم ساعت ده صبح", sat))
    }

    @Test fun clarificationAndOtherTools() {
        val ask = parse("فردا ساعت پنج با رضا جلسه دارم") as Plan.Ask
        assertEquals(task("با رضا جلسه", now.plusDays(1).withHour(17)), parse("${ask.prefix} عصر"))
        assertTrue(parse("فردا با رضا جلسه دارم") is Plan.Ask)
        assertTrue(parse("امروز ساعت هفت صبح جلسه دارم") is Plan.Ask)
        assertTrue(parse("هر جمعه ساعت نه صبح جلسه دارم") is Plan.Ask)
        assertTrue(parse("فردا ساعت ۲۵:۹۰ جلسه دارم") is Plan.Ask)
        listOf("آلارم برای جلسه پنج صبح", "آهنگ قرار رو پخش کن", "به رضا بگو جلسه دارم",
            "به علی پیام دادم اگه تا فردا جواب نداد یادم بنداز").forEach { assertNull(it, parse(it)) }
    }

    @Test fun halfHourWindowsSkipOffGridConflictsAndDeduplicateIds() {
        val busy = listOf(now.withHour(9).withMinute(15), now.withHour(10).withMinute(30))
        val result = TaskPlanner.propose(now, busy, listOf(4L, 4L, 3L))
        assertEquals(mapOf(4L to now.withHour(10), 3L to now.withHour(11)), result)
    }

    @Test fun weekEndsAfterFridayAndNeverAllocatesPastSlots() {
        val friday = now.plusDays(1).withHour(16).withMinute(15)
        assertEquals(mapOf(1L to friday.withMinute(30)), TaskPlanner.propose(friday, emptyList(), listOf(1L, 2L)))
        assertTrue(TaskPlanner.propose(friday.withHour(17), emptyList(), listOf(1L)).isEmpty())
        assertEquals(112, TaskPlanner.propose(now.plusDays(2), emptyList(), (1L..120L).toList()).size)
    }
}
